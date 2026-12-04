#!/bin/sh
# Samba servers in podman for the SMB client's tests (app/src/test/.../smb/SmbServerTest.kt):
#   1445  a user share "data" (teluma / teluma) and a guest share "pub"
#   1446  the same, signing mandatory
#   1447  the same, encryption required
# ./tools/smb_test_server.sh start | stop ; then:
#   SMB_TEST_HOST=127.0.0.1 SMB_TEST_PORT=1445 SMB_TEST_SHARE=data SMB_TEST_USER=teluma SMB_TEST_PASS=teluma SMB_TEST_GUEST=pub \
#   SMB_TEST_SIGNED_PORT=1446 SMB_TEST_ENC_PORT=1447 SMB_TEST_BIG=1 ./gradlew :app:testDebugUnitTest --tests '*SmbServerTest'
set -e
IMAGE=${SMB_IMAGE:-docker.io/dperson/samba}
case "$1" in
start)
    for p in 1445:plain 1446:signed 1447:enc; do
        port=${p%%:*}; kind=${p#*:}
        extra=""
        [ "$kind" = signed ] && extra="-g server signing = mandatory"
        [ "$kind" = enc ] && extra="-g smb encrypt = required"
        podman run -d --rm --name teluma-smb-$kind -p 127.0.0.1:$port:445 "$IMAGE" -p -u "teluma;teluma" \
            -s "data;/data;yes;no;no;teluma" -s "pub;/pub;yes;no;yes" -g "server min protocol = SMB2_02" -g "map to guest = Bad User" \
            ${extra:+"$extra"} >/dev/null
    done
    sleep 3;;
stop)
    podman rm -f teluma-smb-plain teluma-smb-signed teluma-smb-enc >/dev/null 2>&1 || true;;
*) echo "usage: $0 start|stop"; exit 1;;
esac
