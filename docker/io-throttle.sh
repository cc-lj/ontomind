#!/usr/bin/env bash
# =============================================================
# TDB2 批量装载期间给 ontomind-server 容器做块设备写 IOPS 限流
#
# 背景：tdb2.tdbloader 重建散列索引是随机写 I/O 密集型，在慢盘上会把整块盘
# 的 IOPS 打满（宿主机表现为低 CPU、高 loadavg、大量 D 状态）。Docker daemon 的
# create_container 也被拖慢，JupyterHub 默认 60s start_timeout 先放弃后 create 才
# 完成，留下同名孤儿容器，后续 Notebook spawn 永久 409。
#
# ── 两个比例（平台「系统配置参数」里可调）──────────────────────
#   tdb2.bulk-load.io-throttle-ratio       有 Notebook 用户容器时，默认 0.7
#   tdb2.bulk-load.io-throttle-ratio-idle  无 Notebook 用户容器时，默认 0.9
#
#   写 IOPS 上限 = 磁盘写 IOPS 能力 × 对应比例。硬上限，不是权重比例。
#   watch 模式会轮询 docker，自动在「有/无 jupyter-* 容器」之间切换：
#     无用户容器 → 装载可占 90%（idle 比例），其余留给 Docker create 等；
#     检测到用户容器 → 回落到 70%（active 比例），给容器启动留余量。
#   注意：关闭浏览器不会停用户容器（JupyterHub shutdown_on_logout=False），
#   要真正进入 idle 需在 Hub 里停止服务器，或让容器退出。
#   不建议 idle 设 1.0：装载占满 100% 时 docker create 会被拖过 60s，再次产生孤儿。
#
# ── 能力（分母）怎么来 ───────────────────────────────────────
#   优先级 1：TDB2_DISK_WRITE_IOPS（云盘额定写 IOPS，按环境声明）
#   优先级 2：现场采样：两次读 /proc/diskstats，间隔 TDB2_IO_SAMPLE_SECONDS（默认 2s），
#             取整盘实际写 IOPS。需在 tdbloader 运行中采样；若已有旧限流，会先临时解除再采。
#   显式 IOPS：apply N / TDB2_LOAD_WRITE_IOPS 直接指定上限，不再乘比例。
#
# ── 用法（宿主机 root）───────────────────────────────────────
#   sudo bash io-throttle.sh status              # 当前限流/设备/比例/Notebook 状态/loader
#   sudo bash io-throttle.sh probe               # 采样能力，打印 active/idle 两档建议上限
#   sudo bash io-throttle.sh apply               # 按当前是否有 Notebook 选比例并施加一次
#   sudo bash io-throttle.sh apply 4000          # 显式固定值（覆盖比例计算）
#   sudo bash io-throttle.sh watch               # 常驻：装载中自动切换 active/idle，装载结束自动解除
#   sudo bash io-throttle.sh restore             # 解除（写 1000000 ≈ 不限）
#
#   注意：Ctrl-C 退出 watch 会保留最后一次限流值；若在装载结束前退出，之后需手动 restore。
#
# 环境变量：
#   ONTOMIND_SERVER_CONTAINER   容器名，默认 ontomind-server
#   ONTOMIND_SERVER_PORT        后端端口（自动从 docker port 推导，兜底 17387）
#   TDB2_LOAD_WRITE_RATIO       覆盖 active 比例（优先于系统配置）
#   TDB2_LOAD_WRITE_RATIO_IDLE  覆盖 idle 比例（优先于系统配置）
#   TDB2_DISK_WRITE_IOPS        声明磁盘写 IOPS 能力（跳过采样）
#   TDB2_LOAD_WRITE_IOPS        显式上限（优先于比例计算）
#   TDB2_IO_DEVICES             手工指定块设备号（如 "253:1"，多设备空格分隔），跳过自动探测
#   TDB2_IO_SAMPLE_SECONDS      采样窗口，默认 2 秒
#   TDB2_WATCH_INTERVAL         watch 轮询间隔，默认 5 秒
#   TDB2_RATIO_REFRESH_SECONDS  watch 重读系统配置间隔，默认 60 秒
#   TDB2_LOAD_RESTORE_IOPS      restore 值，默认 1000000
#
# 说明：宿主为 cgroup v1（本机 blkio 控制器可用）。容器重建后 cgroup 消失，
#       限流自动失效。宿主调度器为 none 时 ionice/weight 无效，故用 blkio 绝对上限。
# =============================================================
set -euo pipefail

CONTAINER="${ONTOMIND_SERVER_CONTAINER:-ontomind-server}"
EXPLICIT_IOPS="${TDB2_LOAD_WRITE_IOPS:-}"
DISK_IOPS="${TDB2_DISK_WRITE_IOPS:-}"
DEV_OVERRIDE="${TDB2_IO_DEVICES:-}"
SAMPLE_SECONDS="${TDB2_IO_SAMPLE_SECONDS:-2}"
WATCH_INTERVAL="${TDB2_WATCH_INTERVAL:-5}"
RATIO_REFRESH_SECONDS="${TDB2_RATIO_REFRESH_SECONDS:-60}"
RESTORE_IOPS="${TDB2_LOAD_RESTORE_IOPS:-1000000}"
ENV_ACTIVE_RATIO="${TDB2_LOAD_WRITE_RATIO:-}"
ENV_IDLE_RATIO="${TDB2_LOAD_WRITE_RATIO_IDLE:-}"
ACTION="${1:-status}"
ARG_IOPS="${2:-}"

ACTIVE_RATIO="${ENV_ACTIVE_RATIO:-0.7}"
IDLE_RATIO="${ENV_IDLE_RATIO:-0.9}"
RATIO_SOURCE="$([ -n "$ENV_ACTIVE_RATIO$ENV_IDLE_RATIO" ] && echo '环境变量' || echo '默认值')"

log() { printf '%s\n' "$*"; }
warn() { printf '警告: %s\n' "$*" >&2; }
die() { printf '错误: %s\n' "$*" >&2; exit 1; }

[ "$(id -u)" -eq 0 ] || die "需要 root（要写 cgroup 文件）"

CID="$(docker inspect -f '{{.Id}}' "$CONTAINER" 2>/dev/null)" || die "找不到容器 $CONTAINER"

# 兼容 cgroupfs / systemd 两种 cgroup driver
CG=""
for p in "/sys/fs/cgroup/blkio/docker/$CID" "/sys/fs/cgroup/blkio/system.slice/docker-$CID.scope"; do
    if [ -d "$p" ]; then CG="$p"; break; fi
done
[ -n "$CG" ] || die "找不到 $CONTAINER 的 blkio cgroup（宿主可能是 cgroup v2，本脚本面向 v1）"
THROTTLE_FILE="$CG/blkio.throttle.write_iops_device"
[ -w "$THROTTLE_FILE" ] || die "无权限写 $THROTTLE_FILE"

is_ratio() {
    awk -v r="$1" 'BEGIN { exit !(r + 0 > 0 && r + 0 <= 1) }'
}

validate_ratio() {
    is_ratio "$1" || die "$2必须在 (0,1] 之间: $1"
}

validate_pos_int() {
    case "$1" in
        '' | *[!0-9]*) die "IOPS 必须是正整数: '$1'" ;;
    esac
    [ "$1" -gt 0 ] || die "IOPS 必须大于 0"
}

calc_limit() {
    awk -v c="$1" -v r="$2" 'BEGIN { v = int(c * r); if (v < 100) v = 100; print v }'
}

# ---------- 系统配置读取（内部接口对本机直连注入 OPERATOR，免 JWT） ----------
fetch_platform_ratios() {
    command -v curl >/dev/null 2>&1 || return 1
    local port url body pair a i
    port="$(docker port "$CONTAINER" 17387/tcp 2>/dev/null | head -1 | awk -F: '{print $NF}' | tr -d ' ')"
    [ -n "$port" ] || port="${ONTOMIND_SERVER_PORT:-17387}"
    url="http://127.0.0.1:${port}/api/v1/system-configs/tdb2/bulk-load"
    body="$(curl -fsS --noproxy '*' --max-time 5 "$url" 2>/dev/null || true)"
    [ -n "$body" ] || return 1
    if command -v python3 >/dev/null 2>&1; then
        pair="$(printf '%s' "$body" | python3 -c \
            'import sys,json; d=json.load(sys.stdin).get("data") or {}; print(d.get("ioThrottleRatio",""), d.get("ioThrottleRatioIdle",""))' \
            2>/dev/null || true)"
        if [ -n "${pair// /}" ]; then printf '%s\n' "$pair"; return 0; fi
    fi
    a="$(printf '%s' "$body" | grep -o '"ioThrottleRatio"[[:space:]]*:[[:space:]]*[0-9][0-9.]*' | head -1 | grep -o '[0-9][0-9.]*$' || true)"
    i="$(printf '%s' "$body" | grep -o '"ioThrottleRatioIdle"[[:space:]]*:[[:space:]]*[0-9][0-9.]*' | head -1 | grep -o '[0-9][0-9.]*$' || true)"
    [ -n "$a$i" ] || return 1
    printf '%s %s\n' "$a" "$i"
}

# 刷新比例：环境变量优先；否则读系统配置；失败/非法时保留当前值
refresh_ratios() {
    local pair a i new_a new_i
    pair="$(fetch_platform_ratios || true)"
    [ -n "$pair" ] || return 0
    a="${pair%% *}"; i="${pair##* }"
    new_a="$ACTIVE_RATIO"; new_i="$IDLE_RATIO"
    if [ -z "$ENV_ACTIVE_RATIO" ] && [ -n "$a" ]; then new_a="$a"; fi
    if [ -z "$ENV_IDLE_RATIO" ] && [ -n "$i" ]; then new_i="$i"; fi
    if ! is_ratio "$new_a" || ! is_ratio "$new_i"; then
        warn "系统配置比例非法（active=$new_a idle=$new_i），保持当前值"
        return 0
    fi
    if ! awk -v a="$new_a" -v i="$new_i" 'BEGIN { exit !(a + 0 <= i + 0) }'; then
        warn "有 Notebook 占比($new_a) 高于无 Notebook 占比($new_i)，忽略系统配置"
        return 0
    fi
    ACTIVE_RATIO="$new_a"
    IDLE_RATIO="$new_i"
    if [ -z "$ENV_ACTIVE_RATIO$ENV_IDLE_RATIO" ]; then RATIO_SOURCE="系统配置"; else RATIO_SOURCE="系统配置+环境变量"; fi
}

# ---------- 设备发现 ----------
# 优先取容器真实产生过 I/O 的设备；取不到按 Docker data-root 所在设备及父盘推断。
detect_devs() {
    local devs=""
    if [ -n "$DEV_OVERRIDE" ]; then
        local valid
        valid="$(printf '%s\n' "$DEV_OVERRIDE" | tr ' ' '\n' | grep -E '^[0-9]+:[0-9]+$' | sort -u || true)"
        [ -n "$valid" ] || die "TDB2_IO_DEVICES 格式不对（示例 253:1 或 \"253:0 253:1\"）"
        printf '%s\n' "$valid"
        return
    fi
    if [ -r "$CG/blkio.throttle.io_serviced" ]; then
        devs="$(awk '$1 ~ /^[0-9]+:[0-9]+$/ && $2 ~ /^(Read|Write|Sync|Async)$/ {print $1}' \
            "$CG/blkio.throttle.io_serviced" | sort -u || true)"
    fi
    if [ -z "$devs" ]; then
        local root src majmin pk
        root="$(docker info -f '{{.DockerRootDir}}' 2>/dev/null || true)"
        if [ -n "$root" ] && [ -d "$root" ]; then
            src="$(df --output=source "$root" 2>/dev/null | tail -1 | tr -d ' ' || true)"
            if [ -n "$src" ] && [ -b "$src" ]; then
                majmin="$(lsblk -no MAJ:MIN "$src" 2>/dev/null | head -1 | tr -d ' ' || true)"
                [ -n "$majmin" ] && devs="$majmin"
                pk="$(lsblk -no PKNAME "$src" 2>/dev/null | head -1 | tr -d ' ' || true)"
                if [ -n "$pk" ]; then
                    majmin="$(lsblk -no MAJ:MIN "/dev/$pk" 2>/dev/null | head -1 | tr -d ' ' || true)"
                    [ -n "$majmin" ] && devs="${devs}${devs:+$'\n'}${majmin}"
                fi
            fi
        fi
    fi
    [ -n "${devs//[$'\n']/}" ] || die "无法确定 $CONTAINER 的块设备号；请让容器先产生一次 I/O 或手工指定"
    printf '%s\n' "$devs" | sort -u
}

# 采样整盘实际写 IOPS：两次 /proc/diskstats 的 writes_completed 差值 / 秒。
# 多个设备（如 vda 与 vda1）会重复计数，取最大值，不求和。
sample_disk_write_iops() {
    local devs="$1" secs="$2" dev delta max=0
    local -A pre=() post=()
    while IFS= read -r dev; do
        [ -n "$dev" ] || continue
        pre[$dev]="$(awk -v d="$dev" '$1":"$2 == d {print $8}' /proc/diskstats | head -1)"
        [ -n "${pre[$dev]:-}" ] || pre[$dev]=0
    done <<< "$devs"
    sleep "$secs"
    while IFS= read -r dev; do
        [ -n "$dev" ] || continue
        post[$dev]="$(awk -v d="$dev" '$1":"$2 == d {print $8}' /proc/diskstats | head -1)"
        [ -n "${post[$dev]:-}" ] || post[$dev]=0
        delta=$(( post[$dev] - pre[$dev] ))
        [ "$delta" -lt 0 ] && delta=0
        delta=$(( delta / secs ))
        [ "$delta" -gt "$max" ] && max="$delta"
    done <<< "$devs"
    printf '%s\n' "$max"
}

# 保存/恢复当前限流内容（每条规则一行 "major:minor rate"）
save_throttle_content() {
    [ -s "$THROTTLE_FILE" ] || return 0
    awk 'NF >= 2 {print $1, $2}' "$THROTTLE_FILE"
}

restore_throttle_content() {
    local content="$1" dev rate
    [ -n "$content" ] || return 0
    while read -r dev rate; do
        [ -n "$dev" ] || continue
        printf '%s %s\n' "$dev" "$rate" > "$THROTTLE_FILE" 2>/dev/null || true
    done <<< "$content"
}

# 解析磁盘写 IOPS 能力：声明值 > 现场采样（已有旧限流时先临时解除，避免采到被限速后的值）
resolve_capacity() {
    if [ -n "$DISK_IOPS" ]; then
        validate_pos_int "$DISK_IOPS"
        printf '%s\n' "$DISK_IOPS"
        return
    fi
    local devs prev="" capacity
    devs="$(detect_devs)"
    if [ -s "$THROTTLE_FILE" ]; then
        prev="$(save_throttle_content)"
        write_throttle "$RESTORE_IOPS" "$devs"
        sleep 1
    fi
    capacity="$(sample_disk_write_iops "$devs" "$SAMPLE_SECONDS")"
    # 采样失败/磁盘未饱和：把原来的限流恢复，避免「解除后没来得及重新限流」的裸奔窗口
    if [ "$capacity" -lt 500 ] && [ -n "$prev" ]; then
        restore_throttle_content "$prev"
    fi
    printf '%s\n' "$capacity"
}

# ---------- 限流写入 ----------
write_throttle() {
    local iops="$1" devs="${2:-}" dev
    [ -n "$devs" ] || devs="$(detect_devs)"
    while IFS= read -r dev; do
        [ -n "$dev" ] || continue
        printf '%s %s\n' "$dev" "$iops" > "$THROTTLE_FILE" 2>/dev/null || true
    done <<< "$devs"
}

set_limit() {
    local iops="$1" devs dev
    validate_pos_int "$iops"
    devs="$(detect_devs)"
    log "对 $CONTAINER 施加写 IOPS 上限 ${iops}（设备: $(printf '%s' "$devs" | tr '\n' ' ')）"
    while IFS= read -r dev; do
        [ -n "$dev" ] || continue
        if printf '%s %s\n' "$dev" "$iops" > "$THROTTLE_FILE" 2>/dev/null; then
            log "  已设置 $dev -> $iops IOPS"
        else
            log "  跳过 $dev（内核未接受该设备号）"
        fi
    done <<< "$devs"
    echo
    show_status
}

# ---------- 运行态判断 ----------
# 用户 Notebook 容器（DockerSpawner 命名 jupyter-<user>）；ontomind-notebook 是批处理引擎，不算
notebook_active() {
    docker ps --format '{{.Names}}' 2>/dev/null | grep -q '^jupyter-'
}

tdbloader_pids() {
    if command -v pgrep >/dev/null 2>&1; then
        pgrep -af 'tdb2\.tdbloader|org\.apache\.jena\.tdb2' 2>/dev/null || true
    else
        docker top "$CONTAINER" 2>/dev/null | grep -E 'tdb2\.tdbloader|org\.apache\.jena\.tdb2' || true
    fi
}

tdbloader_running() {
    [ -n "$(tdbloader_pids)" ] && return 0
    docker top "$CONTAINER" 2>/dev/null | grep -qE 'tdb2\.tdbloader|org\.apache\.jena\.tdb2'
}

current_ratio() {
    if notebook_active; then printf '%s\n' "$ACTIVE_RATIO"; else printf '%s\n' "$IDLE_RATIO"; fi
}

# 计算上限（比例路径）：显式 IOPS > 能力 × 比例
resolve_limit() {
    local ratio="$1" capacity iops
    capacity="$(resolve_capacity)"
    [ "$capacity" -ge 500 ] || die "磁盘写 IOPS 采样值 ${capacity} 过低（tdbloader 没在跑？）。请：① 装载运行中执行；② TDB2_DISK_WRITE_IOPS 声明额定值；③ apply 显式值"
    iops="$(calc_limit "$capacity" "$ratio")"
    log "磁盘写 IOPS 能力: ${capacity}；按比例 ${ratio} 计算上限: ${iops} IOPS" >&2
    printf '%s\n' "$iops"
}

show_devs_diskstats() {
    local devs="$1" dev
    while IFS= read -r dev; do
        [ -n "$dev" ] || continue
        awk -v d="$dev" '$1":"$2 == d {printf "  %-8s in_flight=%s weighted_ms_io=%s\n", $3, $12, $14}' /proc/diskstats 2>/dev/null || true
    done <<< "$devs"
}

show_status() {
    local devs nb
    devs="$(detect_devs)"
    nb="$(notebook_active && echo '有（jupyter-* 容器运行中 → active 比例）' || echo '无（无 jupyter-* 容器 → idle 比例）')"
    log "容器:   $CONTAINER ($CID)"
    log "cgroup: $CG"
    log "设备:   $(printf '%s' "$devs" | tr '\n' ' ')"
    log "比例:   active=${ACTIVE_RATIO} idle=${IDLE_RATIO}（来源: ${RATIO_SOURCE}）"
    log "Notebook: $nb"
    log "当前写限流（blkio.throttle.write_iops_device）:"
    if [ -s "$THROTTLE_FILE" ]; then sed 's/^/  /' "$THROTTLE_FILE"; else log "  (未设置)"; fi
    log "loadavg: $(cat /proc/loadavg)"
    log "磁盘在途 I/O（in_flight / weighted_ms_io）:"
    show_devs_diskstats "$devs"
    if tdbloader_running; then
        log "tdbloader: 运行中"
        tdbloader_pids | head -5 | sed 's/^/  /' || true
    else
        log "tdbloader: 未发现"
    fi
}

probe() {
    local capacity prev=""
    prev="$(save_throttle_content)"
    capacity="$(resolve_capacity)"
    log "设备: $(detect_devs | tr '\n' ' ')"
    log "磁盘写 IOPS 能力: ${capacity}（来源: $([ -n "$DISK_IOPS" ] && echo '声明值' || echo '现场采样')）"
    log "Notebook: $(notebook_active && echo '有 jupyter-* 容器' || echo '无用户容器')"
    log "有 Notebook 时上限: $(calc_limit "$capacity" "$ACTIVE_RATIO") IOPS（比例 ${ACTIVE_RATIO}）"
    log "无 Notebook 时上限: $(calc_limit "$capacity" "$IDLE_RATIO") IOPS（比例 ${IDLE_RATIO}）"
    [ "$capacity" -ge 500 ] || warn "采样值过低，磁盘可能未饱和（tdbloader 没在跑？）；建议装载运行中再 probe，或用 TDB2_DISK_WRITE_IOPS 声明额定值"
    if [ -n "$prev" ]; then
        restore_throttle_content "$prev"
        log "已恢复 probe 前的限流规则"
    fi
}

# ---------- watch：装载中按 Notebook 状态自动切换 ----------
watch_loop() {
    local capacity="" state="" last_state="" last_iops="" iops ratio last_refresh now
    log "watch 启动：间隔 ${WATCH_INTERVAL}s，比例 active=${ACTIVE_RATIO} idle=${IDLE_RATIO}（${RATIO_SOURCE}），Ctrl-C 退出"
    if ! tdbloader_running && [ -s "$THROTTLE_FILE" ]; then
        warn "当前存在限流但未检测到 tdbloader；若不是装载期，请执行 restore"
    fi
    last_refresh="$(date +%s)"
    while true; do
        now="$(date +%s)"
        if [ $(( now - last_refresh )) -ge "$RATIO_REFRESH_SECONDS" ]; then
            refresh_ratios
            last_refresh="$now"
        fi

        if tdbloader_running; then
            if [ -z "$capacity" ]; then
                capacity="$(resolve_capacity)"
                if [ "$capacity" -lt 500 ]; then
                    warn "采样写 IOPS 仅 ${capacity}，暂不限流（稍后重试）"
                    capacity=""
                    sleep "$WATCH_INTERVAL"
                    continue
                fi
                log "[$(date '+%F %T')] 磁盘写 IOPS 能力: ${capacity}"
            fi
            if notebook_active; then state="active"; else state="idle"; fi
            ratio="$([ "$state" = active ] && printf '%s' "$ACTIVE_RATIO" || printf '%s' "$IDLE_RATIO")"
            iops="$(calc_limit "$capacity" "$ratio")"
            if [ "$state" != "${last_state:-}" ] || [ "$iops" != "${last_iops:-}" ]; then
                write_throttle "$iops"
                if [ "$state" = active ]; then
                    log "[$(date '+%F %T')] tdbloader 运行中，检测到 Notebook → 限流 ${iops} IOPS（比例 ${ratio}）"
                else
                    log "[$(date '+%F %T')] tdbloader 运行中，无 Notebook → 限流 ${iops} IOPS（比例 ${ratio}）"
                fi
                last_state="$state"
                last_iops="$iops"
            fi
        else
            if [ -n "${last_state:-}" ]; then
                write_throttle "$RESTORE_IOPS"
                log "[$(date '+%F %T')] tdbloader 已结束 → 解除限流"
                last_state=""
                last_iops=""
                capacity=""
            fi
        fi
        sleep "$WATCH_INTERVAL"
    done
}

# ---------- main ----------
refresh_ratios
validate_ratio "$ACTIVE_RATIO" "有 Notebook 时占比"
validate_ratio "$IDLE_RATIO" "无 Notebook 时占比"
awk -v a="$ACTIVE_RATIO" -v i="$IDLE_RATIO" 'BEGIN { exit !(a + 0 <= i + 0) }' \
    || die "有 Notebook 占比($ACTIVE_RATIO) 不能高于无 Notebook 占比($IDLE_RATIO)"

case "$ACTION" in
    status)  show_status ;;
    probe)   probe ;;
    apply)
        if [ -n "$ARG_IOPS" ]; then
            validate_pos_int "$ARG_IOPS"
            set_limit "$ARG_IOPS"
        elif [ -n "$EXPLICIT_IOPS" ]; then
            validate_pos_int "$EXPLICIT_IOPS"
            set_limit "$EXPLICIT_IOPS"
        else
            ratio="$(current_ratio)"
            if notebook_active; then state_desc="有 Notebook"; else state_desc="无 Notebook"; fi
            log "当前 ${state_desc}，使用比例 ${ratio}（${RATIO_SOURCE}）"
            set_limit "$(resolve_limit "$ratio")"
        fi
        ;;
    watch)   watch_loop ;;
    restore) set_limit "$RESTORE_IOPS" ;;
    *)
        die "用法: $0 [status | probe | apply [IOPS] | watch | restore]"
        ;;
esac
