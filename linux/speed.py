"""One explicit download through one temporary Xray core, without TUN or system proxy."""
import json
import secrets
import socket
import subprocess
import time

from profiles import Notice

SIZE = 5_000_000
URL = f"https://speed.cloudflare.com/__down?bytes={SIZE}"


def download(port, password):
    # Neither a proxy exclusion from the environment nor a user curlrc may bypass SOCKS.
    result = subprocess.run([
        "/usr/bin/curl", "--disable", "--silent", "--fail", "--config", "-",
        "--proxy", f"socks5h://127.0.0.1:{port}", "--noproxy", "",
        "--max-filesize", str(SIZE), "--max-time", "15", "--output", "/dev/null",
        "--write-out", "%{response_code} %{size_download} %{time_starttransfer} %{time_total}", URL,
    ], input=f'proxy-user = "speed:{password}"\n'.encode(), capture_output=True,
        check=True, timeout=17, env={"LC_ALL": "C"})
    status, length, first, end = result.stdout.split()
    elapsed = float(end) - float(first)
    if status != b"200" or int(length) != SIZE or elapsed <= 0:
        raise ValueError
    return max(0.01, round(8 * SIZE / (elapsed * 1_000_000), 2))


def benchmark(node):
    if node.get("protocol") not in {"vless", "vmess", "trojan", "shadowsocks", "hysteria"}:
        raise Notice("Выберите сервер Xray.")
    password = secrets.token_hex(24)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    config = {
        "log": {"loglevel": "none"},
        "inbounds": [{"listen": "127.0.0.1", "port": port, "protocol": "socks",
                      "settings": {"auth": "password", "accounts": [{"user": "speed", "pass": password}]}}],
        "outbounds": [{k: node[k] for k in ("protocol", "settings", "streamSettings") if k in node}],
    }
    try:
        with subprocess.Popen(["/usr/bin/xray", "run", "-format", "json", "-c", "stdin:"],
                              stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL, env={}) as proc:
            try:
                proc.stdin.write(json.dumps(config).encode())
                proc.stdin.close()
                deadline = time.monotonic() + 3
                while proc.poll() is None and time.monotonic() < deadline:
                    try:
                        with socket.create_connection(("127.0.0.1", port), timeout=.2):
                            pass
                    except ConnectionRefusedError:
                        time.sleep(.04)
                        continue
                    return download(port, password)
                raise ValueError
            finally:
                proc.kill()
    except FileNotFoundError:
        raise Notice("Для замера нужны Xray и curl.") from None
    except (OSError, ValueError, subprocess.SubprocessError):
        raise Notice("Не удалось скачать тестовые 5 МБ через этот сервер. Проверьте узел и повторите замер.") from None
