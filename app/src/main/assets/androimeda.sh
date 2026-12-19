#!/system/bin/sh
# Androimeda container runtime. Runs as root (Magisk / KernelSU / APatch su).
#
# Boots a full Android userspace (a redroid OCI image) in its own mount, pid,
# uts, ipc and network namespaces on the *host kernel*. No emulation and no
# hypervisor: guest code runs directly on the CPU, which is what makes it fast
# and what lets you nest another instance inside the guest.
#
#   androimeda.sh check
#   androimeda.sh extract <layer.tar.gz> <rootfs>
#   androimeda.sh start <id> <rootfs> <datadir> <netindex> <init> [boot args...]
#   androimeda.sh stop <id> <netindex>
#   androimeda.sh status <id>

BASE=/data/adb/androimeda
SELF="$0"

die() { echo "error=$*"; exit 1; }

cmd_check() {
    echo "uid=$(id -u)"
    echo "kernel=$(uname -r)"
    echo "arch=$(uname -m)"
    if grep -qw binder /proc/filesystems; then echo "binderfs=1"; else echo "binderfs=0"; fi
    echo "selinux=$(getenforce 2>/dev/null)"
    [ -d /data/adb/magisk ] && echo "manager=Magisk $(magisk -v 2>/dev/null)"
    [ -d /data/adb/ksu ] && echo "manager=KernelSU"
    [ -d /data/adb/ap ] && echo "manager=APatch"
    for t in unshare nsenter pivot_root ip iptables tar setsid pgrep; do
        command -v $t >/dev/null || echo "missing=$t"
    done
    mkdir -p $BASE && echo "base=$BASE"
}

cmd_extract() {
    blob="$1"; root="$2"
    mkdir -p "$root" || die "mkdir $root"
    tar -xzpf "$blob" -C "$root" || die "tar failed on $(basename "$blob")"
    # Apply OCI whiteouts left by this layer.
    find "$root" -name '.wh.*' 2>/dev/null | while read -r wh; do
        dir=$(dirname "$wh"); name=$(basename "$wh")
        if [ "$name" = ".wh..wh..opq" ]; then
            rm -f "$wh"
        else
            rm -rf "$dir/${name#.wh.}" "$wh"
        fi
    done
    echo "ok=1"
}

host_upstream() { ip route get 1.1.1.1 2>/dev/null | sed -n 's/.* dev \([^ ]*\).*/\1/p' | head -1; }

net_up() {
    cpid=$1; n=$2
    h=am$n; sub=10.88.$n
    ip link del $h 2>/dev/null
    ip link add $h type veth peer name amg$n || die "veth"
    ip link set amg$n netns $cpid
    ip addr add $sub.1/24 dev $h
    ip link set $h up
    nsenter -t $cpid -n ip link set amg$n name eth0
    nsenter -t $cpid -n ip addr add $sub.2/24 dev eth0
    nsenter -t $cpid -n ip link set lo up
    nsenter -t $cpid -n ip link set eth0 up
    nsenter -t $cpid -n ip route add default via $sub.1

    echo 1 > /proc/sys/net/ipv4/ip_forward
    # Host apps (us) reach the guest through the main table, ahead of Android's
    # per-network fwmark rules.
    ip rule add to $sub.0/24 lookup main priority 9000 2>/dev/null
    up=$(host_upstream)
    [ -n "$up" ] && ip rule add iif $h lookup $up priority 9001 2>/dev/null
    iptables -t nat -A POSTROUTING -s $sub.0/24 ! -o $h -j MASQUERADE
    iptables -I FORWARD -i $h -j ACCEPT
    iptables -I FORWARD -o $h -j ACCEPT
}

net_down() {
    n=$1; h=am$n; sub=10.88.$n
    ip link del $h 2>/dev/null
    while ip rule del to $sub.0/24 lookup main 2>/dev/null; do :; done
    while ip rule del iif $h 2>/dev/null; do :; done
    iptables -t nat -D POSTROUTING -s $sub.0/24 ! -o $h -j MASQUERADE 2>/dev/null
    iptables -D FORWARD -i $h -j ACCEPT 2>/dev/null
    iptables -D FORWARD -o $h -j ACCEPT 2>/dev/null
}

is_running() { [ -f "$1/pid" ] && kill -0 "$(cat "$1/pid")" 2>/dev/null; }

cmd_start() {
    id=$1; root=$2; data=$3; n=$4; shift 4
    run=$BASE/run/$id
    mkdir -p "$run" "$data"
    if is_running "$run"; then echo "ip=10.88.$n.2"; echo "already=1"; return 0; fi
    grep -qw binder /proc/filesystems || die "this kernel has no binderfs (CONFIG_ANDROID_BINDERFS)"
    [ -x "$root/init" ] || die "rootfs is incomplete"

    rm -f "$run/go"
    setsid unshare -f -m -u -i -n -p -- sh "$SELF" stage2 "$id" "$root" "$data" "$@" \
        > "$run/log" 2>&1 < /dev/null &
    upid=$!
    cpid=""
    for _ in $(seq 100); do
        cpid=$(pgrep -P $upid | head -1)
        [ -n "$cpid" ] && break
        sleep 0.05
    done
    [ -n "$cpid" ] || die "namespace did not start: $(tail -3 "$run/log")"
    echo $cpid > "$run/pid"
    echo $n > "$run/net"
    net_up $cpid $n
    touch "$run/go"
    echo "pid=$cpid"
    echo "ip=10.88.$n.2"
}

# Runs as PID 1 of the new namespaces.
cmd_stage2() {
    id=$1; R=$2; data=$3; shift 3
    run=$BASE/run/$id
    while [ ! -f "$run/go" ]; do sleep 0.05; done

    hostname androimeda
    mount --make-rprivate /
    mount --bind "$R" "$R"
    mount --bind "$data" "$R/data"

    mount -t tmpfs -o mode=755,nosuid tmpfs "$R/dev"
    for spec in null:1:3 zero:1:5 full:1:7 random:1:8 urandom:1:9 kmsg:1:11 tty:5:0 ptmx:5:2 fuse:10:229; do
        IFS=: read -r name ma mi <<EOF
$spec
EOF
        mknod -m 666 "$R/dev/$name" c "$ma" "$mi"
    done
    mkdir -p "$R/dev/net" "$R/dev/pts" "$R/dev/shm" "$R/dev/binderfs"
    mknod -m 666 "$R/dev/net/tun" c 10 200
    mount -t devpts -o newinstance,ptmxmode=0666 devpts "$R/dev/pts"
    mount -t binder binder "$R/dev/binderfs" || { echo "binderfs mount failed"; exit 1; }
    for b in binder hwbinder vndbinder; do ln -s binderfs/$b "$R/dev/$b"; done
    # GPU nodes, when the kernel exposes a DRM render node.
    for g in /dev/dri/*; do [ -e "$g" ] && mkdir -p "$R/dev/dri" && mount --bind "$g" "$R/dev/dri/${g##*/}"; done

    mount -t proc proc "$R/proc"
    mount -t sysfs sysfs "$R/sys"

    cd "$R" || exit 1
    mkdir -p .oldroot
    pivot_root . .oldroot || exit 1
    exec /system/bin/sh -c 'umount -l /.oldroot; rmdir /.oldroot; exec "$@"' sh "$@"
}

cmd_stop() {
    id=$1; n=$2
    run=$BASE/run/$id
    if is_running "$run"; then
        kill -9 "$(cat "$run/pid")"
        for _ in $(seq 40); do is_running "$run" || break; sleep 0.05; done
    fi
    rm -f "$run/pid" "$run/go"
    net_down $n
    echo "stopped=1"
}

cmd_status() {
    run=$BASE/run/$1
    if is_running "$run"; then echo "running=1"; echo "ip=10.88.$(cat "$run/net").2"; else echo "running=0"; fi
}

case "$1" in
    check) shift; cmd_check "$@" ;;
    extract) shift; cmd_extract "$@" ;;
    start) shift; cmd_start "$@" ;;
    stage2) shift; cmd_stage2 "$@" ;;
    stop) shift; cmd_stop "$@" ;;
    status) shift; cmd_status "$@" ;;
    *) die "unknown command $1" ;;
esac
