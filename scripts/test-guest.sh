#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Runs the guest tests that check themselves (each prints "done" when everything held) on
# the device, one ikernel per test, and the host-side tests. Needs scripts/build.sh and
# scripts/build-guest.sh to have run. Stops a system booted with scripts/boot.sh; with
# IDROID_TARGET=app the tests run on the app's firmware beside the app's system, which goes
# on (scripts/run.sh); with IDROID_TARGET=local they run on this machine (arm64 Linux), no
# device and no adb.
#   scripts/test-guest.sh [--no-host] [test...]
cd "$(dirname "$0")/.." || exit 1
HOST=1
if [ "${1:-}" = --no-host ]; then HOST=0; shift; fi
TESTS="${*:-foundation installtxn spawn fork appfork xpcreply xpcburst manyports portsets surfacetiles bigdir volattr pwritev openlock punchrace setattrlist clone mementry mainpanel panelpower workloops workloop_sync bootfixes vmreclaim fileport killed terminate exitquiet mincore persona auditsession settid issetugid isa portchurn devid workgroup remapshare vmcopy sendonce machnotify rwlock condtarget decoderthreads semshare surfaceport network kqclear hidmotion motionattitude timebase itimer aio torch quickactions csreplace once location remove}"
# Android SELinux can deny the shell user pathname Unix sockets. The app and
# local targets run this by default. A shell with permission can request it explicitly.
if [ -z "$*" ] && [ "${IDROID_TARGET:-shell}" != shell ]; then TESTS="$TESTS loopdgram"; fi
if [ -z "$*" ]; then TESTS="$TESTS micaccess"; fi
if [ -z "$*" ]; then TESTS="$TESTS taskdyld"; fi
if [ "${IDROID_PREPARE:-}" != skip ]; then
  IDROID_PREPARE=only scripts/run.sh || exit 1
fi
failed=0
for t in $TESTS; do
  if IDROID_PREPARE=skip scripts/run.sh /usr/local/bin/$t 2>&1 | grep -q '^done$'; then
    echo "ok      $t"
  else
    echo "FAILED  $t"
    failed=1
  fi
done
if [ -z "$*" ] && [ "$HOST" = 1 ]; then
  if host_out=$(scripts/test-host.sh 2>&1) && printf '%s\n' "$host_out" | grep -q '^done$'; then
    echo "ok      locktest (host)"
  else
    echo "FAILED  locktest (host)"
    failed=1
  fi
fi
exit $failed
