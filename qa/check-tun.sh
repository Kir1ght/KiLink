#!/usr/bin/env bash
set -euo pipefail
umask 077
qa=$(cd "$(dirname "$0")" && pwd)
src="$qa/../linux"
package=$(realpath "${1:?Specify extracted Arch package root}")
kernel=$(realpath "${2:?Specify vmlinuz}")
module=$(realpath "${3:?Specify matching tun.ko.xz}")
busybox=$(realpath "${4:?Specify static busybox}")
b=$(mktemp -d "$PWD/kilink-test.XXXXXXXX")
trap 'rm -rf -- "$b"' EXIT
# The outer directory is private. Inside the image unprivileged UIDs need
# traversal rights on /usr and read access to Python and the rule databases.
umask 022
g="$b/root"
mkdir -p "$g"/{usr/{bin,lib/kilink},etc/kilink,lib64,bin,proc,sys,dev,tmp,run}
touch "$g/kilink-qa-guest"
case "${5:-ru}" in
    ru) ;;
    selective) touch "$g/selective" ;;
    *.json) cp "$5" "$g/android-ru.json" ;;
    *) exit 2 ;;
esac
ln -sfn usr/lib "$g/lib"
cp "$busybox" "$g/bin/busybox"
ln -sfn busybox "$g/bin/sh"
cp /usr/bin/{ip,python3.14,xray} "$g/usr/bin/"
ln -sfn python3.14 "$g/usr/bin/python"
cp "$package/usr/lib/kilink/client" "$g/usr/lib/kilink/"
cp "$package/usr/lib/kilink/"{meter,routing,netdelay}.py "$g/usr/lib/kilink/"
cp "$package/usr/bin/kilink" "$g/usr/bin/kilink"
mkdir -p "$g/usr/share/kilink"
mkdir -p "$g/var/lib/kilink"
cp "$package/usr/share/kilink/"*.{txt,dat} "$g/usr/share/kilink/"
cp "$package/usr/share/kilink/config.example.json" "$g/usr/share/kilink/"
cmp "$src/config.example.json" "$g/usr/share/kilink/config.example.json"
rmdir "$g/etc/kilink"
printf 'kilink:x:956:956::/:/bin/false\nroot:x:0:0::/:/bin/sh\n' > "$g/etc/passwd"
cp /lib64/ld-linux-x86-64.so.2 "$g/lib64/"
mkdir -p "$g/usr/lib/python3.14/"
cp /usr/lib/python3.14/*.py "$g/usr/lib/python3.14/"
cp -r /usr/lib/python3.14/{lib-dynload,encodings,collections,json,re,importlib,urllib,pathlib,concurrent,logging,string} "$g/usr/lib/python3.14/"
ldd /usr/bin/{python3.14,ip,xray} "$g/usr/lib/kilink/client" /usr/lib/python3.14/lib-dynload/*.so | awk '/=> \//{print $3}' | sort -u | xargs cp -t "$g/usr/lib/"
xz -dc "$module" > "$g/tun.ko"
cp "$qa/guest-init" "$g/init"
chmod +x "$g/init"
cd "$g"
find . -print0 | cpio -o --null --owner=0:0 -H newc > "$b/root.cpio"
timeout 125 qemu-system-x86_64 -m 1088M -accel kvm -cpu host -smp 2 -kernel "$kernel" \
    -initrd "$b/root.cpio" -append 'console=ttyS0 loglevel=7 panic=-1' -nic none \
    -nographic -no-reboot 2>&1 | tee "$b/console.log"
grep -q '249 QEMU PASS' "$b/console.log"
