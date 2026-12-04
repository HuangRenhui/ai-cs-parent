#!/usr/bin/env bash
# 单容器启动编排：nginx → MySQL → Redis → etcd → MinIO → Milvus → 9 个 JVM
# 所有组件只绑容器内回环地址，对外只有 nginx 的 80 端口。

set -euo pipefail

BOOT_FILE="${BOOT_FILE:-/tmp/boot.txt}"
log() {
    printf '[allinone] %s\n' "$*"
    printf '%s %s\n' "$(date +%H:%M:%S)" "$*" >>"$BOOT_FILE" 2>/dev/null || true
}

MYSQL_DATABASE="${MYSQL_DATABASE:-ai_customer_service}"
MYSQL_USER="${MYSQL_USER:-ai_cs_user}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-}"
REDIS_PASSWORD="${REDIS_PASSWORD:-}"
MINIO_ROOT_USER="${MINIO_ROOT_USER:-minioadmin}"
MINIO_ROOT_PASSWORD="${MINIO_ROOT_PASSWORD:-minioadmin}"
MYSQL_SOCKET=/tmp/mysqld.sock

# 容器内所有组件都在本机回环地址，给后端模块兜底的标准环境变量。
# 外部注入的值优先；这样即使部署时漏配 env 也能启动，不必依赖某个部署脚本。
export SPRING_DATASOURCE_URL="${SPRING_DATASOURCE_URL:-jdbc:mysql://127.0.0.1:3306/ai_customer_service?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false}"
export SPRING_DATASOURCE_USERNAME="${SPRING_DATASOURCE_USERNAME:-$MYSQL_USER}"
export SPRING_DATASOURCE_PASSWORD="${SPRING_DATASOURCE_PASSWORD:-$MYSQL_PASSWORD}"
export SPRING_MAIN_ALLOW_BEAN_DEFINITION_OVERRIDING="${SPRING_MAIN_ALLOW_BEAN_DEFINITION_OVERRIDING:-true}"

if [ -z "$MYSQL_PASSWORD" ]; then log "缺少 MYSQL_PASSWORD，拒绝启动"; exit 1; fi
if [ -z "$REDIS_PASSWORD" ]; then log "缺少 REDIS_PASSWORD，拒绝启动"; exit 1; fi

mkdir -p /data/mysql /data/redis /data/etcd /data/minio /app/logs /tmp/logs
: >"$BOOT_FILE" 2>/dev/null || true
: >/tmp/app.log 2>/dev/null || true
chmod 644 "$BOOT_FILE" /tmp/app.log 2>/dev/null || true

# ---------- 前置 nginx：探针立刻可达 ----------
log "启动 nginx（80 → 本机 8080/8081）"
nginx || { log "nginx 启动失败"; exit 1; }

# ---------- MySQL ----------
if [ ! -d /data/mysql/mysql ]; then
    log "初始化 MySQL 数据目录"
    mysqld --no-defaults --initialize-insecure --user=root --basedir=/usr --datadir=/data/mysql >/tmp/mysql-init.log 2>&1
fi
log "启动 mysqld"
mysqld --no-defaults --user=root --basedir=/usr \
    --datadir=/data/mysql --socket="$MYSQL_SOCKET" --pid-file=/tmp/mysqld.pid \
    --port=3306 --bind-address=127.0.0.1 --mysqlx=0 --skip-name-resolve \
    --character-set-server=utf8mb4 --collation-server=utf8mb4_general_ci \
    --default-time-zone=+08:00 --max-connections=200 \
    --performance-schema=OFF --innodb-buffer-pool-size=256M \
    >/tmp/mysqld.out 2>&1 &

mysql_ready=0
for _ in $(seq 1 90); do
    if mysqladmin --no-defaults --socket="$MYSQL_SOCKET" -uroot ping >/dev/null 2>&1; then mysql_ready=1; break; fi
    sleep 2
done
if [ "$mysql_ready" -ne 1 ]; then log "mysqld 未就绪"; tail -n 60 /tmp/mysqld.out || true; exit 1; fi

log "初始化数据库 $MYSQL_DATABASE 与账号 $MYSQL_USER"
mysql --no-defaults --socket="$MYSQL_SOCKET" -uroot <<SQL
CREATE DATABASE IF NOT EXISTS ${MYSQL_DATABASE} DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE USER IF NOT EXISTS '${MYSQL_USER}'@'%' IDENTIFIED BY '${MYSQL_PASSWORD}';
ALTER USER '${MYSQL_USER}'@'%' IDENTIFIED BY '${MYSQL_PASSWORD}';
GRANT ALL PRIVILEGES ON ${MYSQL_DATABASE}.* TO '${MYSQL_USER}'@'%';
FLUSH PRIVILEGES;
SQL

if [ ! -d /data/mysql/seeded ]; then
    log "导入种子 SQL"
    for f in $(ls /opt/seed/*.sql 2>/dev/null | sort); do
        log "  导入 $(basename "$f")"
        mysql --no-defaults --socket="$MYSQL_SOCKET" -uroot "$MYSQL_DATABASE" <"$f" || { log "导入 $f 失败"; exit 1; }
    done
    mkdir -p /data/mysql/seeded
else
    log "已有种子数据，跳过导入"
fi

# ---------- Redis ----------
log "启动 redis-server"
redis-server --port 6379 --bind 127.0.0.1 --dir /data/redis \
    --appendonly yes --requirepass "$REDIS_PASSWORD" --maxmemory 128mb \
    --maxmemory-policy noeviction --daemonize no >/tmp/redis.out 2>&1 &

# ---------- etcd ----------
log "启动 etcd"
etcd --data-dir /data/etcd \
    --listen-client-urls http://127.0.0.1:2379 --advertise-client-urls http://127.0.0.1:2379 \
    --listen-peer-urls http://127.0.0.1:2380 --initial-advertise-peer-urls http://127.0.0.1:2380 \
    --initial-cluster default=http://127.0.0.1:2380 \
    >/tmp/etcd.out 2>&1 &

# ---------- MinIO ----------
log "启动 MinIO"
MINIO_ROOT_USER="$MINIO_ROOT_USER" MINIO_ROOT_PASSWORD="$MINIO_ROOT_PASSWORD" \
    minio server /data/minio --console-address ":9001" >/tmp/minio.out 2>&1 &

for _ in $(seq 1 30); do
    if curl -sf http://127.0.0.1:2379/health >/dev/null 2>&1 && curl -sf http://127.0.0.1:9000/minio/health/live >/dev/null 2>&1; then break; fi
    sleep 1
done

# ---------- Milvus ----------
log "启动 Milvus standalone"
sed -i 's/etcd:2379/127.0.0.1:2379/g; s/minio:9000/127.0.0.1:9000/g' /milvus/configs/milvus.yaml 2>/dev/null || true
(cd /milvus/bin && ./milvus run standalone >/tmp/milvus.out 2>&1 &)
for _ in $(seq 1 90); do
    if (echo >/dev/tcp/127.0.0.1/19530) >/dev/null 2>&1; then log "Milvus 19530 已就绪"; break; fi
    sleep 2
done

# ---------- 9 个后端模块 ----------
log "启动后端模块"
JVM_OPTS="-Xms96m -Xmx192m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai"
declare -A MAIN_CLASS=(
    [gateway]=com.ai.cs.gateway.GatewayApplication
    [websocket]=com.ai.cs.websocket.WebSocketApplication
    [agent]=com.ai.cs.aiagent.AiAgentApplication
    [knowledge]=com.ai.cs.knowledge.KnowledgeApplication
    [base-service]=com.ai.cs.base.BaseServiceApplication
    [workorder]=com.ai.cs.workorder.WorkOrderApplication
    [open]=com.ai.cs.open.OpenApplication
    [ops]=com.ai.cs.ops.OpsApplication
    [job]=com.ai.cs.job.JobApplication
)
for spec in gateway:8080 websocket:8081 agent:8082 knowledge:8083 base-service:8084 workorder:8085 open:8086 ops:8087 job:8088; do
    name="${spec%%:*}"
    if [ "$name" = "gateway" ]; then libdir=/app/jars/gateway-lib; else libdir=/app/jars/lib; fi
    java $JVM_OPTS -cp "/app/jars/$name.jar:$libdir/*" "${MAIN_CLASS[$name]}" >>/tmp/app.log 2>&1 &
    log "  $name 已拉起（${spec##*:}）"
done

log "全部组件已启动；启动详情见 $BOOT_FILE"
wait
