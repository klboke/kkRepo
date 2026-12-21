#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
deploy/regional-file/init.sh
mvn=${MVN:-mvn}
if [ "$mvn" = mvn ] && [ -x .local/mvn ]; then mvn="$PWD/.local/mvn"; fi
case "$mvn" in ./*|.local/*) mvn="$PWD/$mvn";; esac
"$mvn" -B -ntp -pl server -am -DskipTests package spring-boot:repackage >.local/logs/regional-build 2>&1
cp server/target/kkrepo-server-*.jar .local/next.jar
mv .local/next.jar .local/regional.jar
