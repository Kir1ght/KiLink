"""Unprivileged KiLink window. Only explicit actions invoke sudo or fetch a feed."""
import base64
import binascii
import json
import os
import subprocess
import sys
from http.client import HTTPException, HTTPSConnection
from urllib.parse import parse_qs, unquote, urlsplit

from PyQt6.QtCore import Qt, QThread, QTimer
from PyQt6.QtWidgets import (
    QApplication,
    QCheckBox,
    QComboBox,
    QFormLayout,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMenu,
    QPushButton,
    QSpinBox,
    QStackedWidget,
    QStyle,
    QSystemTrayIcon,
    QVBoxLayout,
    QWidget,
)

UNIT = "kilink.service"
SYSTEMCTL = "/usr/bin/systemctl"
MODES = ("auto", "direct", "vk")
LIMIT = 1024 * 1024


class Notice(Exception):
    """Only these messages are safe to display. Never echo URLs or credentials."""


def decode(value):
    return base64.b64decode(value + "=" * (-len(value) % 4), altchars=b"-_", validate=True).decode()


def parse_node(link):
    url = urlsplit(link)
    if (url.scheme not in ("vless", "trojan") or not url.hostname or not url.port
            or not url.username or url.password is not None):
        raise ValueError
    fields = parse_qs(url.query, max_num_fields=80)

    def field(name, default=""):
        return fields.get(name, [default])[0]

    security = field("security", "tls" if url.scheme == "trojan" else "none")
    network = field("type", "tcp")
    if security not in ("tls", "reality", "none") or network not in ("tcp", "raw", "ws", "grpc", "xhttp"):
        raise ValueError
    if url.scheme == "trojan" and security == "none":
        raise ValueError
    if field("headerType", "none") != "none" or field("encryption", "none") != "none":
        raise ValueError
    stream = {"network": network, "security": security}
    if security != "none":
        tls = {"serverName": field("sni") or url.hostname}
        if field("fp"):
            tls["fingerprint"] = field("fp")
        if security == "reality":
            if not field("pbk"):
                raise ValueError
            tls.update(publicKey=field("pbk"), shortId=field("sid"), spiderX=field("spx"))
            tls.setdefault("fingerprint", "chrome")
        elif field("alpn"):
            tls["alpn"] = field("alpn").split(",")
        stream[security + "Settings"] = tls
    if network == "ws":
        stream["wsSettings"] = {"path": field("path", "/"), "host": field("host")}
    elif network == "grpc":
        stream["grpcSettings"] = {"serviceName": field("serviceName"), "multiMode": field("mode") == "multi"}
    elif network == "xhttp":
        stream["xhttpSettings"] = {"path": field("path", "/"), "host": field("host"), "mode": field("mode", "auto")}
    server = {"address": url.hostname, "port": url.port}
    if url.scheme == "vless":
        user = {"id": unquote(url.username), "encryption": "none"}
        if field("flow"):
            user["flow"] = field("flow")
        server["users"] = [user]
        settings = {"vnext": [server]}
    else:
        server["password"] = unquote(url.username)
        settings = {"servers": [server]}
    return {"protocol": url.scheme, "settings": settings, "streamSettings": stream}


def import_nodes(text):
    text = text.strip()
    if text.startswith("https://"):
        url = urlsplit(text)
        if url.username is not None or not url.hostname or url.port not in (None, 443):
            raise Notice("Нужна прямая HTTPS-ссылка на подписку, порт 443.")
        connection = HTTPSConnection(url.hostname, timeout=12)
        try:
            path = (url.path or "/") + ("?" + url.query if url.query else "")
            connection.request("GET", path, headers={"User-Agent": "KiLink/2.4.9"})
            response = connection.getresponse()
            if response.status != 200:
                raise Notice("Сервер не вернул подписку. Используйте прямую ссылку без перенаправлений.")
            raw = response.read(LIMIT + 1)
            if len(raw) > LIMIT:
                raise Notice("Размер подписки превышает 1 МиБ.")
            text = raw.decode("utf-8-sig").strip()
        finally:
            connection.close()
    if "://" not in text:
        try:
            text = decode("".join(text.split()))
        except (binascii.Error, ValueError):
            raise Notice("Вставьте ссылку VLESS, Trojan или HTTPS-подписку.") from None
    nodes = []
    skipped = 0
    for line in text.splitlines():
        if not line.strip():
            continue
        try:
            node = parse_node(line.strip())
        except (ValueError, UnicodeError):
            skipped += 1
            continue
        if node not in nodes:
            nodes.append(node)
        if len(nodes) > 64:
            raise Notice("Слишком много серверов. Максимум — 64.")
    if not nodes:
        raise Notice("Подходящих серверов нет. Поддерживаются ссылки VLESS и Trojan.")
    return nodes, skipped


def describe(node):
    settings = node["settings"]
    servers = settings.get("vnext") or settings.get("servers") or [settings]
    return f"{node['protocol'].upper()}  ·  {servers[0].get('address', 'Сервер')}"


def privileged(command, request=None):
    result = subprocess.run(
        ["/usr/bin/sudo", *command], check=False, capture_output=True, timeout=120,
        input=json.dumps(request).encode() if request else b"",
    )
    if result.returncode:
        if b"nodes" in result.stderr or b"vk.peer" in result.stderr:
            raise Notice("В профиле остался пример. Нажмите «Настроить профиль» и укажите свой сервер.")
        if b"--init" in result.stderr:
            raise Notice("Профиль ещё не создан. Нажмите «Настроить профиль» и сохраните параметры.")
        raise Notice("Команда не выполнена. Проверьте sudo в терминале и профиль: sudo kilink --check")
    if request:
        response = json.loads(result.stdout)
        if "error" in response:
            raise Notice(response["error"])
        return response


def profile(request):
    return privileged(["/usr/bin/kilink", "--profile"], request)


def service_status():
    result = subprocess.run(
        [SYSTEMCTL, "show", UNIT, "-p", "ActiveState", "-p", "UnitFileState", "-p", "SubState"],
        text=True, capture_output=True, check=True, timeout=4,
    )
    return dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)


class Task(QThread):
    def __init__(self, work):
        super().__init__()
        self.work = work
        self.error = None
        self.value = None

    def run(self):
        try:
            self.value = self.work()
        except Notice as error:
            self.error = str(error)
        except (OSError, ValueError, HTTPException, subprocess.SubprocessError, RecursionError):
            self.error = "Операция не выполнена. Проверьте адрес, доступ к службе и параметры профиля."


def button(text, action):
    item = QPushButton(text)
    item.clicked.connect(action)
    return item


def secret(placeholder):
    field = QLineEdit()
    field.setEchoMode(QLineEdit.EchoMode.Password)
    field.setPlaceholderText(placeholder)
    return field


class Window(QWidget):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("KiLink")
        self.setMinimumWidth(440)
        self.resize(486, 590)
        self.worker = self.poll = None
        self.active = self.enabled = self.known = False
        self.config = {}
        self.nodes = []
        self.revision = None
        self.dirty = False
        self.setStyleSheet("""
          QWidget {background:#11141c; color:#e7ebfa; font: 10pt sans-serif;}
          QLabel#logo {font:bold 20pt sans-serif;}
          QLabel#hint {color:#b4c3df;}
          QFrame#card, QFrame#card QLabel {background:#1c2332; border-radius:14px;}
          QLabel#state {font:bold 14pt sans-serif; color:#b6cdfd;}
          QPushButton,QLineEdit,QComboBox,QSpinBox {background:#252d3e; padding:9px;
             border:1px solid #354057; border-radius:9px; min-height:18px;}
          QPushButton:hover {background:#364560;}
          QPushButton#power {background:#adc8ff; color:#102344; font-weight:bold; padding:12px;}
          QPushButton#load {background:#2a3d60; color:#c2d7ff; font-weight:bold;}
          QPushButton:disabled,QPushButton#power:disabled,QPushButton#load:disabled {background:#242a38; color:#818ca0;}
          QLineEdit:focus,QComboBox:focus {border:1px solid #adc8ff;}
          QCheckBox {spacing:8px; padding:4px;}
        """)
        layout = QVBoxLayout(self)
        layout.setContentsMargins(22, 18, 22, 18)
        layout.setSpacing(12)
        header = QHBoxLayout()
        logo = QLabel("KiLink")
        logo.setObjectName("logo")
        header.addWidget(logo)
        header.addStretch()
        header.addWidget(QLabel("Arch Linux   ·   2.4.9-3"))
        layout.addLayout(header)
        card = QFrame()
        card.setObjectName("card")
        card_layout = QVBoxLayout(card)
        card_layout.setContentsMargins(16, 16, 16, 16)
        self.state = QLabel("Проверка службы…")
        self.state.setObjectName("state")
        card_layout.addWidget(self.state)
        self.power = button("Подключить VPN", self.toggle)
        self.power.setObjectName("power")
        card_layout.addWidget(self.power)
        layout.addWidget(card)
        self.autostart = QCheckBox("Подключать при загрузке системы")
        self.autostart.clicked.connect(self.change_autostart)
        layout.addWidget(self.autostart)
        self.editor = QWidget()
        editor = QVBoxLayout(self.editor)
        editor.setContentsMargins(0, 0, 0, 0)
        row = QHBoxLayout()
        row.addWidget(QLabel("Профиль"))
        row.addStretch()
        self.load = button("Настроить профиль", self.load_profile)
        self.load.setObjectName("load")
        row.addWidget(self.load)
        editor.addLayout(row)
        self.mode = QComboBox()
        self.mode.addItems(["Авто · по очереди при сбое", "Прямой · выбранный сервер", "VK Звонки"])
        editor.addWidget(self.mode)
        self.pages = QStackedWidget()
        page = QWidget()
        xray = QVBoxLayout(page)
        xray.setContentsMargins(0, 4, 0, 0)
        self.servers = QComboBox()
        self.servers.setPlaceholderText("Серверы не загружены")
        self.servers.setMinimumContentsLength(12)
        self.servers.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
        xray.addWidget(self.servers)
        self.link = secret("VLESS, Trojan или HTTPS-подписка")
        xray.addWidget(self.link)
        actions = QHBoxLayout()
        actions.addWidget(button("Импортировать", self.add_nodes))
        actions.addWidget(button("Удалить выбранный", self.remove_node))
        xray.addLayout(actions)
        self.pages.addWidget(page)
        page = QWidget()
        vk = QFormLayout(page)
        vk.setContentsMargins(0, 4, 0, 0)
        self.peer = QLineEdit()
        self.peer.setPlaceholderText("IPv4:порт")
        self.hashes = secret("Хеши звонков")
        self.password = secret("Пароль подключения")
        self.workers = QSpinBox()
        self.workers.setRange(1, 32)
        self.workers.setValue(4)
        for title, field in (("Сервер", self.peer), ("Звонки", self.hashes),
                             ("Пароль", self.password), ("Потоки", self.workers)):
            vk.addRow(title, field)
        self.pages.addWidget(page)
        editor.addWidget(self.pages)
        self.save = button("Сохранить профиль", self.save_profile)
        editor.addWidget(self.save)
        layout.addWidget(self.editor)
        self.hint = QLabel()
        self.hint.setObjectName("hint")
        self.hint.setTextFormat(Qt.TextFormat.PlainText)
        self.hint.setWordWrap(True)
        self.hint.setMinimumHeight(52)
        self.hint.setText("Нажмите «Настроить профиль». Если sudo запросит пароль, введите его в терминале.")
        layout.addWidget(self.hint)
        self.tray = QSystemTrayIcon(self.style().standardIcon(QStyle.StandardPixmap.SP_ComputerIcon), self)
        self.tray.setToolTip("KiLink")
        self.tray_option = QCheckBox("При закрытии сворачивать в трей")
        self.tray_option.setEnabled(QSystemTrayIcon.isSystemTrayAvailable())
        self.tray_option.toggled.connect(self.tray.setVisible)
        layout.addWidget(self.tray_option)
        menu = QMenu(self)
        menu.addAction("Открыть KiLink", self.show_window)
        menu.addAction("Закрыть окно, оставить службу", self.quit_window)
        self.tray.setContextMenu(menu)
        self.tray.activated.connect(self.show_window)
        self.mode.currentIndexChanged.connect(self.changed)
        self.servers.currentIndexChanged.connect(self.changed)
        for field in (self.peer, self.hashes, self.password):
            field.textEdited.connect(self.changed)
        self.workers.valueChanged.connect(self.changed)
        self.timer = QTimer(self)
        self.timer.timeout.connect(self.refresh)
        self.timer.start(4000)
        self.controls()
        self.refresh()

    def changed(self):
        self.pages.setCurrentIndex(int(self.mode.currentIndex() == 2))
        self.dirty = True
        self.controls()

    def controls(self):
        free = self.worker is None
        self.power.setText("Отключить VPN" if self.active else "Подключить VPN")
        self.power.setEnabled(free and self.known and (self.active or not self.dirty))
        self.autostart.setChecked(self.enabled)
        self.autostart.setEnabled(free and self.known and (self.enabled or not self.dirty))
        self.editor.setEnabled(free)
        self.load.setText("Сбросить изменения" if self.dirty else "Настроить профиль")
        self.mode.setEnabled(self.revision is not None)
        self.pages.setEnabled(self.revision is not None)
        self.save.setEnabled(self.dirty and self.known and not self.active)

    def refresh(self):
        if self.poll or self.worker:
            return
        self.poll = Task(service_status)
        self.poll.finished.connect(self.status_ready)
        self.poll.start()

    def status_ready(self):
        data = self.poll.value or {}
        self.poll = None
        state = data.get("ActiveState")
        self.known = state in ("active", "activating", "deactivating", "inactive", "failed", "reloading")
        self.active = self.known and state not in ("inactive", "failed")
        self.enabled = data.get("UnitFileState") == "enabled"
        self.state.setText({
            "active": "Служба работает", "inactive": "VPN отключён", "activating": "Запуск службы…",
            "failed": "Ошибка запуска", "deactivating": "Остановка…", "reloading": "Перезапуск…",
        }.get(state, "Служба недоступна"))
        self.controls()

    def run(self, work, done, message="Подтвердите sudo в терминале, если появится запрос пароля."):
        if self.worker:
            return
        self.hint.setText(message)
        self.done = done
        self.worker = Task(work)
        self.worker.finished.connect(self.completed)
        self.controls()
        self.worker.start()

    def completed(self):
        task, self.worker = self.worker, None
        if task.error:
            self.hint.setText(task.error)
        else:
            try:
                self.done(task.value)
            except (TypeError, KeyError, IndexError, ValueError, AttributeError):
                self.hint.setText("Не удалось прочитать профиль. Проверьте sudo kilink --check.")
        self.done = None
        self.controls()
        self.refresh()

    def load_profile(self):
        self.run(lambda: profile({"action": "read"}), self.populate)

    def populate(self, result):
        config = result["profile"] or {}
        self.config = config
        nodes = config.get("nodes", [])
        self.nodes = [node for node in nodes if '"vpn.example.org"' not in json.dumps(node)]
        selected = config.get("selected", 0)
        if not isinstance(selected, int) or not 0 <= selected < len(nodes) or nodes[selected] not in self.nodes:
            selected = 0
        else:
            selected = self.nodes.index(nodes[selected])
        self.mode.setCurrentIndex(MODES.index(config.get("mode", "auto")))
        self.servers.clear()
        for node in self.nodes:
            self.servers.addItem(describe(node))
        self.servers.setCurrentIndex(selected if self.nodes else -1)
        vk = config.get("vk", {})
        peer = vk.get("peer", "")
        self.peer.setText("" if peer == "192.0.2.1:9000" else peer)
        for key, field in (("hashes", self.hashes), ("password", self.password)):
            value = vk.get(key, "")
            field.setText("" if value.startswith("REPLACE_WITH_") else value)
        self.workers.setValue(vk.get("workers", 4))
        self.revision = result["revision"]
        self.dirty = False
        self.hint.setText("Для сохранения изменений отключите VPN." if self.active else
                          "Импортируйте ссылку или выберите VK Звонки. Затем сохраните профиль.")
        self.controls()

    def add_nodes(self):
        text = self.link.text()
        self.run(lambda: import_nodes(text), self.imported, "Чтение ссылки…")

    def imported(self, result):
        nodes, skipped = result
        existing = self.nodes
        additions = [node for node in nodes if node not in existing]
        if len(existing) + len(additions) > 64:
            self.hint.setText("Слишком много серверов. Максимум — 64.")
            return
        self.nodes = existing + additions
        self.servers.clear()
        self.servers.addItems([describe(node) for node in self.nodes])
        self.servers.setCurrentIndex(self.nodes.index(nodes[0]))
        self.link.clear()
        self.changed()
        self.hint.setText(f"Добавлено: {len(additions)}. Пропущено: {skipped}. Проверьте выбор и сохраните профиль.")

    def remove_node(self):
        index = self.servers.currentIndex()
        if index >= 0:
            self.nodes.pop(index)
            self.servers.removeItem(index)
            self.changed()

    def save_profile(self):
        mode = MODES[self.mode.currentIndex()]
        if mode == "vk" and not all((self.peer.text().strip(), self.hashes.text().strip(), self.password.text())):
            self.hint.setText("Укажите IPv4:порт, хеши звонков и пароль подключения.")
            return
        if mode != "vk" and self.servers.currentIndex() < 0:
            self.hint.setText("Сначала импортируйте сервер.")
            return
        vk = dict(self.config.get("vk", {}), peer=self.peer.text().strip(), hashes=self.hashes.text().strip(),
                  password=self.password.text(), workers=self.workers.value())
        config = dict(self.config, uid=os.getuid(), mode=mode, nodes=self.nodes,
                      selected=max(0, self.servers.currentIndex()), vk=vk)
        request = {"action": "save", "profile": config, "revision": self.revision}

        def saved(result):
            self.config = config
            self.revision = result["revision"]
            self.dirty = False
            self.hint.setText("Профиль сохранён. Нажмите «Подключить VPN» для запуска.")

        self.run(lambda: profile(request), saved)

    def toggle(self):
        command = "stop" if self.active else "start"
        self.manage(command)

    def change_autostart(self, checked):
        self.manage("enable" if checked else "disable")

    def manage(self, command):
        def apply():
            if command in ("start", "enable"):
                privileged(["/usr/bin/kilink", "--check"])
            privileged([SYSTEMCTL, command, UNIT])
        self.run(apply, lambda _: self.hint.setText({
            "start": "Служба запущена. Доступность сервера проверяется отдельно.",
            "stop": "Служба остановлена.", "disable": "Автозапуск выключен.",
            "enable": "Автозапуск включён со следующей загрузки.",
        }[command]))

    def show_window(self):
        self.showNormal()
        self.raise_()
        self.activateWindow()

    def quit_window(self):
        self.tray_option.setChecked(False)
        self.close()

    def closeEvent(self, event):
        if self.worker:
            self.hint.setText("Дождитесь завершения операции.")
            event.ignore()
        elif self.tray.isVisible():
            self.hide()
            event.ignore()
        else:
            self.timer.stop()
            if self.poll:
                self.poll.wait()
            event.accept()


if __name__ == "__main__":
    if os.geteuid() == 0:
        raise SystemExit("Откройте KiLink без sudo.")
    app = QApplication(sys.argv)
    window = Window()
    window.show()
    sys.exit(app.exec())
