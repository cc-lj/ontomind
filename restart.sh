#!/bin/bash
# =============================================================
# OntoMind Platform Service Manager (Linux/Docker)
# Usage: ./restart.sh [all|docker|docker-dev|infra|stop|logs|status|build|update|uninstall|backup|restore]
# Target: Linux x86_64 + Ubuntu 24.04
# =============================================================

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

# 加载 .env 环境变量（如果存在）
if [ -f "$SCRIPT_DIR/docker/.env" ]; then
    set -a
    source "$SCRIPT_DIR/docker/.env"
    set +a
fi

COMPOSE_FILE="$SCRIPT_DIR/docker/docker-compose.yml"
COMPOSE_DEV_FILE="$SCRIPT_DIR/docker/docker-compose.dev.yml"
COMPOSE_INFRA_FILE="$SCRIPT_DIR/docker/docker-compose.infra.yml"

# 与 deploy-export.sh 生成的 deploy.sh 同一口径：SERVER_MEM_LIMIT 留空（或 auto）时，
# 按宿主机物理内存 − 4G 自动设置 server 容器上限（64G→60G、32G→约 28G；≤8G 取 75%）。
# 显式配置则不再自动。直接 `docker compose up` 走 compose 默认 28G。
resolve_mem_limit() {
    if [ -n "${SERVER_MEM_LIMIT:-}" ] && [ "${SERVER_MEM_LIMIT}" != "auto" ] && [ "${SERVER_MEM_LIMIT}" != "AUTO" ]; then
        return 0
    fi
    [ -r /proc/meminfo ] || return 0
    local total_mb reserve_mb limit_mb
    total_mb=$(awk '/^MemTotal:/{print int($2/1024)}' /proc/meminfo)
    [ -n "$total_mb" ] && [ "$total_mb" -gt 0 ] 2>/dev/null || return 0
    if [ "$total_mb" -gt 8192 ]; then
        reserve_mb=4096
    else
        reserve_mb=$((total_mb / 4))
    fi
    limit_mb=$((total_mb - reserve_mb))
    export SERVER_MEM_LIMIT="${limit_mb}M"
    echo "SERVER_MEM_LIMIT 未配置，按宿主机内存 ${total_mb}MB 自动设为 ${limit_mb}M（预留 ${reserve_mb}MB）"
}

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m' # No Color

print_header() {
    echo -e "${BLUE}"
    echo "========================================"
    echo "   OntoMind Platform Service Manager"
    echo "========================================"
    echo -e "${NC}"
}

print_status() {
    echo -e "${GREEN}[OK]${NC} $1"
}

print_warning() {
    echo -e "${YELLOW}[WARN]${NC} $1"
}

print_error() {
    echo -e "${RED}[ERROR]${NC} $1"
}

wait_for_service() {
    local host=$1
    local port=$2
    local name=$3
    local max_wait=${4:-60}
    local waited=0

    echo -n "Waiting for $name on $host:$port ..."
    while ! nc -z "$host" "$port" 2>/dev/null; do
        if [ $waited -ge $max_wait ]; then
            echo -e " ${RED}TIMEOUT${NC}"
            return 1
        fi
        sleep 2
        waited=$((waited + 2))
        echo -n "."
    done
    echo -e " ${GREEN}OK${NC}"
}

start_infra() {
    print_header
    echo "Starting infrastructure (PostgreSQL + Redis)..."

    if [ ! -f "$COMPOSE_INFRA_FILE" ]; then
        print_error "docker-compose.infra.yml not found"
        exit 1
    fi

    docker compose -f "$COMPOSE_INFRA_FILE" up -d

    echo ""
    wait_for_service localhost 5432 "PostgreSQL" 60
    wait_for_service localhost 6379 "Redis" 30

    print_status "Infrastructure ready"
    echo ""
    echo "  PostgreSQL:  localhost:5432"
    echo "  Redis:       localhost:6379"
}

stop_infra() {
    echo "Stopping infrastructure..."
    docker compose -f "$COMPOSE_INFRA_FILE" down 2>/dev/null || true
    print_status "Infrastructure stopped"
}

start_docker() {
    print_header
    echo "Starting all services via Docker Compose..."

    if [ ! -f "$COMPOSE_FILE" ]; then
        print_error "docker-compose.yml not found"
        exit 1
    fi

    resolve_mem_limit
    docker compose -f "$COMPOSE_FILE" up -d

    echo ""
    echo "Waiting for services to be ready..."
    sleep 10

    wait_for_service localhost 17386 "Nginx" 120
    wait_for_service localhost 17387 "Backend" 120
    wait_for_service localhost 8001 "Agent" 60

    print_status "All services ready"
    echo ""
    echo "  Frontend:    http://localhost:17386/ontomind"
    echo "  Backend API: http://localhost:17387"
    echo "  Agent API:   http://localhost:8001"
    echo ""
    echo "  Default login: admin / admin123"
}

start_docker_dev() {
    print_header
    echo "Starting development services..."

    if [ ! -f "$COMPOSE_DEV_FILE" ]; then
        print_error "docker-compose.dev.yml not found"
        exit 1
    fi

    docker compose -f "$COMPOSE_DEV_FILE" up -d

    echo ""
    wait_for_service localhost 5432 "PostgreSQL" 60
    wait_for_service localhost 6379 "Redis" 30

    print_status "Development environment ready"
}

stop_docker() {
    echo "Stopping all Docker services..."
    docker compose -f "$COMPOSE_FILE" down 2>/dev/null || true
    docker compose -f "$COMPOSE_DEV_FILE" down 2>/dev/null || true
    print_status "All services stopped"
}

show_logs() {
    local service=$2
    if [ -n "$service" ]; then
        echo "Showing logs for $service (Ctrl+C to exit)..."
        docker compose -f "$COMPOSE_FILE" logs -f "$service"
    else
        echo "Showing all logs (Ctrl+C to exit)..."
        docker compose -f "$COMPOSE_FILE" logs -f
    fi
}

show_status() {
    print_header
    echo "Service Status:"
    echo ""

    echo "Docker Containers:"
    docker ps --filter "name=ontomind" --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}" 2>/dev/null || echo "No containers running"
    echo ""
}

build_images() {
    local no_cache="${1:-}"
    print_header
    if [ "$no_cache" = "--no-cache" ]; then
        echo "Building Docker images (no cache)..."
        docker compose -f "$COMPOSE_FILE" build --no-cache
    else
        echo "Building Docker images..."
        docker compose -f "$COMPOSE_FILE" build
    fi
    print_status "Images built successfully"
}

update_images() {
    print_header
    echo "Pulling latest base images and rebuilding..."
    docker compose -f "$COMPOSE_FILE" pull postgres redis
    docker compose -f "$COMPOSE_FILE" build
    print_status "Images updated, restarting services..."
    resolve_mem_limit
    docker compose -f "$COMPOSE_FILE" up -d
    print_status "Update complete"
}

uninstall_all() {
    local keep_data="${1:-}"
    if [ "$keep_data" = "--keep-data" ]; then
        echo "Stopping and removing containers (keeping data volumes)..."
        docker compose -f "$COMPOSE_FILE" down 2>/dev/null || true
        docker compose -f "$COMPOSE_DEV_FILE" down 2>/dev/null || true
        docker compose -f "$COMPOSE_INFRA_FILE" down 2>/dev/null || true
        print_status "Containers removed, data volumes preserved"
    else
        print_warning "This will delete all containers AND data volumes!"
        read -p "Confirm uninstall? Type YES to continue: " confirm
        if [ "$confirm" != "YES" ]; then
            echo "Cancelled"
            exit 0
        fi
        docker compose -f "$COMPOSE_FILE" down -v 2>/dev/null || true
        docker compose -f "$COMPOSE_DEV_FILE" down -v 2>/dev/null || true
        docker compose -f "$COMPOSE_INFRA_FILE" down -v 2>/dev/null || true
        print_status "All containers and data volumes removed"
    fi
}

# Main
case "${1:-all}" in
    infra)
        start_infra
        ;;
    stop-infra)
        stop_infra
        ;;
    docker)
        start_docker
        ;;
    docker-dev)
        start_docker_dev
        ;;
    stop)
        stop_docker
        ;;
    logs)
        show_logs "$@"
        ;;
    status)
        show_status
        ;;
    build)
        build_images "$2"
        ;;
    update)
        update_images
        ;;
    uninstall)
        uninstall_all "$2"
        ;;
    backup)
        if [ -f "$SCRIPT_DIR/docker/backup.sh" ]; then
            bash "$SCRIPT_DIR/docker/backup.sh" "$2"
        else
            print_error "backup.sh not found in docker/"
            exit 1
        fi
        ;;
    restore)
        if [ -f "$SCRIPT_DIR/docker/restore.sh" ]; then
            bash "$SCRIPT_DIR/docker/restore.sh" "$2"
        else
            print_error "restore.sh not found in docker/"
            exit 1
        fi
        ;;
    all)
        start_docker
        ;;
    *)
        echo "Usage: $0 {all|infra|stop-infra|docker|docker-dev|stop|logs|status|build|update|uninstall|backup|restore}"
        echo ""
        echo "  all              - Start all services via Docker Compose (production)"
        echo "  infra            - Start infrastructure only (PostgreSQL, Redis)"
        echo "  stop-infra       - Stop infrastructure"
        echo "  docker           - Start all services via Docker Compose (production)"
        echo "  docker-dev       - Start development services"
        echo "  stop             - Stop all services"
        echo "  logs [svc]       - Show Docker logs (optional: specific service)"
        echo "  status           - Show service status"
        echo "  build [--no-cache] - Build Docker images"
        echo "  update           - Pull base images, rebuild and restart"
        echo "  uninstall [--keep-data] - Remove containers (optionally keep data)"
        echo "  backup [dir]     - Backup database, Redis, files and TDB2"
        echo "  restore <file>   - Restore from backup file"
        exit 1
        ;;
esac
