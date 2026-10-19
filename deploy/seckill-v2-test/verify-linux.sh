#!/bin/sh
# Run only in an owned disposable container; inputs are read-only mounts, outputs /experiment.
set -eu
: "${SECKILL_V2_TEST_MYSQL_PASSWORD:?disposable test MySQL credential required}"
task6_run=$(mktemp -d /experiment/hm-sk-v2-linux.XXXXXXXX)
case "$task6_run" in /experiment/hm-sk-v2-linux.*) ;; *) exit 2 ;; esac
mkdir -p "$task6_run/jdk" "$task6_run/work" "$task6_run/m2" "$task6_run/home"
printf 'EXPERIMENT_WORK_DIR=%s\n' "$task6_run"
printf 'EXPERIMENT_START_UTC='; date -u '+%Y-%m-%dT%H:%M:%S.%3NZ'
printf '%s  %s\n' 'ce79869e1307ed8ee1e2baa86a412b1eb5b75d10a01006d788a6f968bcfaee94' /readonly-jdk.tar.gz | sha256sum -c -
tar -xzf /readonly-jdk.tar.gz -C "$task6_run/jdk" --strip-components=1
cp -R /readonly-src/pom.xml /readonly-src/src "$task6_run/work/"
cp -R /readonly-m2/. "$task6_run/m2/"
# Remove only copied mirror-origin bookkeeping; the host Maven repository stays read-only.
find "$task6_run/m2" -name _remote.repositories -type f -delete
export JAVA_HOME="$task6_run/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
export JAVA_TOOL_OPTIONS="-Duser.timezone=Asia/Shanghai -Duser.home=$task6_run/home"
# The carrier's default working directory may not be traversable with cap-drop ALL.
cd "$task6_run/work"
java -version
java -XshowSettings:properties -version 2>&1 | sed -n '/user.timezone/p'
sh /readonly-maven/bin/mvn -v
set +e
# No dependency download, retries or readiness bypass; one full fixed nine-scenario run.
timeout 180s sh /readonly-maven/bin/mvn -o -B "-Dmaven.repo.local=$task6_run/m2" -Dtest=SeckillV2LiveIntegrationTest -DseckillV2.live=true test > /experiment/live.log 2>&1
result=$?
set -e
cat /experiment/live.log
if [ -d "$task6_run/work/target/surefire-reports" ]; then
    cp -R "$task6_run/work/target/surefire-reports" /experiment/surefire-reports
fi
printf 'EXPERIMENT_MAVEN_EXIT=%s\n' "$result"
printf 'EXPERIMENT_FINISH_UTC='; date -u '+%Y-%m-%dT%H:%M:%S.%3NZ'
exit "$result"
