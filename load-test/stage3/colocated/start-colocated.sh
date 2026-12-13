#!/bin/sh
set -eu

child_pids=''

children_are_running() {
    for pid in $child_pids; do
        if kill -0 "$pid" 2>/dev/null; then
            return 0
        fi
    done
    return 1
}

stop_children() {
    trap '' TERM INT
    for pid in $child_pids; do
        kill -TERM "$pid" 2>/dev/null || true
    done

    remaining=10
    while [ "$remaining" -gt 0 ] && children_are_running; do
        sleep 0.5
        remaining=$((remaining - 1))
    done
    for pid in $child_pids; do
        kill -KILL "$pid" 2>/dev/null || true
        wait "$pid" 2>/dev/null || true
    done
    rm -f /run/booking-18185.pid /run/booking-18186.pid
}

start_booking() {
    port=$1
    java -Xms64m -Xmx256m -jar /opt/booking/booking.jar \
        --server.address=0.0.0.0 --server.port="$port" \
        --management.endpoints.web.exposure.include=health,prometheus \
        --management.metrics.distribution.percentiles-histogram.http.server.requests=true \
        --ticketing.admission.checkout-capacity=10 &
    pid=$!
    child_pids="$child_pids $pid"
    printf '%s\n' "$pid" > "/run/booking-$port.pid"
}

trap stop_children EXIT
trap 'exit 0' TERM INT

if [ ! -f /opt/booking/booking.jar ]; then
    echo 'Missing /opt/booking/booking.jar' >&2
    exit 1
fi

sed -e 's/server host\.docker\.internal:18185;/server 127.0.0.1:18185;/' \
    -e 's/server host\.docker\.internal:18186;/server 127.0.0.1:18186;/' \
    /etc/ticketing/stage3.conf > /etc/nginx/conf.d/default.conf
nginx -t

start_booking 18185
start_booking 18186
nginx -g 'daemon off;' &
child_pids="$child_pids $!"

while :; do
    for pid in $child_pids; do
        if ! kill -0 "$pid" 2>/dev/null; then
            status=0
            wait "$pid" || status=$?
            echo "Colocated service process $pid exited with status $status" >&2
            if [ "$status" -eq 0 ]; then
                status=1
            fi
            exit "$status"
        fi
    done
    sleep 0.5
done
