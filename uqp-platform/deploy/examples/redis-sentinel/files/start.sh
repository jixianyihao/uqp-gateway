#!/bin/sh
set -eu
umask 077

state_dir=/run/cache
master_group=mymaster
service_domain="${RELEASE_NAME}-headless.${POD_NAMESPACE}.svc.${CLUSTER_DOMAIN}"
self="${POD_NAME}.${service_domain}"

pod_address() {
    printf '%s-%s.%s' "$RELEASE_NAME" "$1" "$service_domain"
}

run_cli() {
    REDISCLI_AUTH="$REDIS_PASSWORD" timeout 3 redis-cli --raw "$@"
}

redis_cli() {
    run_cli -p 6379 "$@"
}

sentinel_cli() {
    run_cli -p 26379 "$@"
}

# Check all three individually so two answers cannot come from the same Pod.
quorum_master() {
    for peer in 0 1 2; do
        response=$(sentinel_cli -h "$(pod_address "$peer")" \
            SENTINEL get-master-addr-by-name "$master_group" 2>/dev/null) || continue
        for ordinal in 0 1 2; do
            candidate=$(pod_address "$ordinal")
            if [ "$response" = "$(printf '%s\n6379' "$candidate")" ]; then
                printf '%s\n' "$candidate"
                break
            fi
        done
    done | awk '++votes[$0] == 2 { print }'
}

is_other_primary() {
    [ -n "$1" ] && [ "$1" != "$self" ] &&
        [ "$(redis_cli -h "$1" ROLE 2>/dev/null | sed -n '1p')" = master ]
}

check_password() {
    [ "${#1}" -ge 16 ]
}

redis_replication_info() {
    redis_cli INFO replication 2>/dev/null | tr -d '\r'
}

replica_synced() {
    printf '%s\n' "$1" | grep -qx 'master_link_status:up' &&
        printf '%s\n' "$1" | grep -qx 'master_sync_in_progress:0'
}

open_replica_after_sync() {
    upstream=$1
    while :; do
        if replica_synced "$(redis_replication_info)" &&
            [ "$(redis_cli CONFIG SET bind 0.0.0.0 replica-priority 100 2>/dev/null)" = OK ]; then
            return
        fi
        # Keep following a confirmed primary if it changes during this initial sync.
        elected=$(quorum_master)
        if [ "$elected" != "$upstream" ] && is_other_primary "$elected" &&
            [ "$(redis_cli REPLICAOF "$elected" 6379 2>/dev/null)" = OK ]; then
            upstream=$elected
        fi
        sleep 2
    done
}

start_redis() {
    conf="$state_dir/redis.conf"
    cat > "$conf" <<EOF
port 6379
bind 0.0.0.0
dir $state_dir
requirepass "$REDIS_PASSWORD"
masterauth "$REDIS_PASSWORD"
replica-announce-ip $self
replica-announce-port 6379
save ""
appendonly no
repl-diskless-sync yes
repl-diskless-load swapdb
min-replicas-to-write 1
min-replicas-max-lag 5
maxmemory-policy noeviction
EOF

    bootstrap="$state_dir/allow-bootstrap"
    echo 'Waiting for two Sentinels to agree on a primary'
    while :; do
        master=$(quorum_master)
        if [ "$master" = "$self" ] && [ -f "$bootstrap" ]; then
            # The operator grants one empty start. Consume it before opening port 6379.
            rm "$bootstrap"
            echo 'Starting an empty primary with one-time operator authorization'
            exec redis-server "$conf" --maxmemory "$REDIS_MAXMEMORY"
        fi
        if is_other_primary "$master"; then
            rm -f "$bootstrap"
            echo "Joining $master as a replica"
            # Sentinel may still have stale INFO for this address. Expose only after sync.
            open_replica_after_sync "$master" &
            exec redis-server "$conf" --maxmemory "$REDIS_MAXMEMORY" \
                --bind 127.0.0.1 --replicaof "$master" 6379 --replica-priority 0
        fi
        sleep 2
    done
}

start_sentinel() {
    conf="$state_dir/sentinel.conf"
    if [ ! -s "$conf" ]; then
        master=$(quorum_master)
        master=${master:-$(pod_address 0)}
        cat > "$conf.new" <<EOF
port 26379
bind 0.0.0.0
dir $state_dir
requirepass "$REDIS_PASSWORD"
sentinel sentinel-pass "$REDIS_PASSWORD"
sentinel resolve-hostnames yes
sentinel announce-hostnames yes
sentinel announce-ip $self
sentinel announce-port 26379
sentinel monitor $master_group $master 6379 2
sentinel auth-pass $master_group "$REDIS_PASSWORD"
sentinel down-after-milliseconds $master_group 5000
sentinel failover-timeout $master_group 60000
sentinel parallel-syncs $master_group 1
EOF
        mv "$conf.new" "$conf"
    fi
    exec redis-server "$conf" --sentinel
}

case "${1:-}" in
    redis|sentinel)
        if ! check_password "${REDIS_PASSWORD:-}"; then
            echo 'REDIS_PASSWORD must be at least 16 characters' >&2
            exit 1
        fi
        if [ "$1" = redis ]; then
            start_redis
        else
            start_sentinel
        fi
        ;;
    redis-ready)
        info=$(redis_replication_info)
        if printf '%s\n' "$info" | grep -qx 'role:master'; then
            printf '%s\n' "$info" | grep -Eq '^min_slaves_good_slaves:[1-9][0-9]*$'
        else
            replica_synced "$info" && printf '%s\n' "$info" | grep -qx 'slave_priority:100'
        fi
        ;;
    sentinel-ready)
        [ "$(sentinel_cli PING 2>/dev/null)" = PONG ]
        ;;
    *) exit 2 ;;
esac
