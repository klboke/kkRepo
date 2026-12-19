#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
deploy/read-only-replica/init.sh
mvn=${MVN:-mvn}
if [ "$mvn" = mvn ] && [ -x .local/mvn ]; then mvn="$PWD/.local/mvn"; fi
case "$mvn" in ./*|.local/*) mvn="$PWD/$mvn";; esac
if [ ! -s .local/primary.jar ]; then
  mkdir -p .local/upstream
  git archive f9cb1142b35b6e8bebba9bcea45135c14a8108b6 | tar -xf - -C .local/upstream
  (cd .local/upstream && "$mvn" -B -ntp -pl server -am -DskipTests package spring-boot:repackage) >.local/logs/primary-build 2>&1
  cp .local/upstream/server/target/kkrepo-server-*.jar .local/primary.jar
fi
"$mvn" -B -ntp -pl server -am -DskipTests package spring-boot:repackage >.local/logs/reader-build 2>&1
cp server/target/kkrepo-server-*.jar .local/next.jar
mv .local/next.jar .local/reader.jar
