# Сборка KiLink 2.5.0

Для Arch Linux x86_64 перейдите в `linux/`, выполните `bash test-isolated.sh` и `makepkg` от обычного пользователя. Для тестов требуется `bubblewrap`: он изолирует сеть и сокет управления службой. См. [инструкцию](linux/README.md). До публикации проверьте файлы `.BUILDINFO`, `.PKGINFO` и строки бинарника на наличие локальных путей и данных сборщика.

## Android

Проверенная среда: Linux x86_64, JDK 21, Android SDK 37, Build Tools 36.0.0, Gradle Wrapper 9.4.1. Задайте `JAVA_HOME` и `ANDROID_HOME`. Для первой загрузки зависимостей нужен интернет. Перед сборкой из корня проверьте готовые бинарные компоненты:

```bash
sha256sum -c SHA256SUMS
cd mobile
bash gradlew -Pcsqtt.abis=arm64-v8a :app:assembleDebug :share:assembleDebug
```

Для разработки используйте эмулятор или отдельное устройство. Отладочную сборку нельзя установить поверх подписанной версии с другим ключом.

## Проверки

Из `mobile/`:

```bash
export KILINK_TRAFFIC_QA="$PWD/build/qa/xray"
export KIRI_FACE_CAPTURES="$PWD/build/qa/screens"
bash gradlew --no-build-cache -Pcsqtt.abis=arm64-v8a -ProotUiTests=true \
  :app:testDebugUnitTest :share:testDebugUnitTest :app:lintDebug :share:lintDebug
cargo test --locked --manifest-path rust-client/Cargo.toml -- --test-threads=3
python3 -B ../deploy/test_deploy.py
```

Проверьте итоги в `{app,share}/build/reports/lint-results-debug.txt`. При повторном запуске для создания снимков и тестовых конфигураций добавьте `--rerun-tasks`. Для локальной проверки подписок нужен исполняемый файл Xray для Linux (в выпуске использован 26.12.22):

```bash
xray run -test -c "$KILINK_TRAFFIC_QA/strict.json"
python3 ../qa/check-subscriptions.py "$(command -v xray)" "$KILINK_TRAFFIC_QA/subscriptions"
```

## Транспорт VK

Для Gradle уже приложен `app/src/main/jniLibs/arm64-v8a/libclient.so`. Это исполняемый файл Rust для Android. Исходники — `rust-client/`, контрольная сумма — первая строка `../SHA256SUMS`. Для его пересборки в 248 использовались Cargo с `rustc 1.100.0`, target `aarch64-linux-android` и Android NDK r28c. Пример из `mobile/` с `ANDROID_NDK_HOME`, указывающим на каталог NDK:

```bash
export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
export CC_aarch64_linux_android=aarch64-linux-android26-clang
export AR_aarch64_linux_android=llvm-ar
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_aarch64_linux_android"
export CARGO_TARGET_DIR="$PWD/build/client"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/build/cargo --remap-path-prefix=$PWD=/source"
cargo build --manifest-path rust-client/Cargo.toml --release --locked --target aarch64-linux-android
cp "$CARGO_TARGET_DIR/aarch64-linux-android/release/client" app/src/main/jniLibs/arm64-v8a/libclient.so
```

В выпуске общий каталог инструментов, кэшей и результатов сборки заменён на `/build` через `--remap-path-prefix`. В других окружениях проверяйте пути в строках бинарника перед публикацией. Версии инструментов и расположение кэшей могут влиять на хеш. `libxray.so` и `libxray_fd.so` поставляются отдельно; вторая библиотека передаёт дескриптор VPN обычному процессу Xray.

## Подпись

Ключи и пароли в репозиторий не входят. Для официального обновления необходим исходный ключ. Используйте защищённые переменные окружения `KEYSTORE_FILE` (абсолютный путь), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. Из `mobile/`:

```bash
export PATH="$ANDROID_HOME/build-tools/36.0.0:$PATH"
bash gradlew --no-daemon -Pcsqtt.abis=arm64-v8a \
  :app:verifyReleaseSigning :app:assembleRelease :share:assembleRelease
apksigner sign --ks "$KEYSTORE_FILE" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:KEYSTORE_PASSWORD --key-pass env:KEY_PASSWORD \
  --out share/build/KiLink-Share.apk share/build/outputs/apk/release/share-release-unsigned.apk
bash ../qa/check-release.sh app/build/outputs/apk/release/app-arm64-v8a-release.apk
apksigner verify --verbose --print-certs share/build/KiLink-Share.apk
```

Вторым аргументом `check-release.sh` можно передать APK предыдущего выпуска. Скрипт проверит пакет, подпись и рост версии без установки. SHA-256 сертификата обоих пакетов: `d9d5331e9ed7e84a9ad21be6109fcb27a93537c927807f359e4c1e2dc4d8e694`.
