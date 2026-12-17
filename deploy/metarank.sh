#!/bin/bash

set -euxo pipefail
OPTS=${JAVA_OPTS:-"-Xmx1g -verbose:gc"}

# JDK 25 warns on JNI loads (lightgbm, xgboost, rocksdb) and on sun.misc.Unsafe use by Scala lazy vals
JDK_OPTS="--enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow"

exec /usr/bin/java $JDK_OPTS $OPTS -cp "/app/*" ai.metarank.main.Main "$@"

