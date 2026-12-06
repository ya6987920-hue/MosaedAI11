#!/bin/sh
# Gradle wrapper launcher (POSIX). بيشغّل Gradle 8.7 المحدد بـ gradle/wrapper/gradle-wrapper.properties.
# إذا gradle-wrapper.jar ناقص، شغّل أولاً:  sh setup-wrapper.sh
APP_HOME=$(cd "$(dirname "$0")" && pwd -P) || exit 1
CLASSPATH=$APP_HOME/gradle/wrapper/gradle-wrapper.jar

if [ ! -f "$CLASSPATH" ]; then
    echo "gradle-wrapper.jar مو موجود. شغّل: sh setup-wrapper.sh" >&2
    exit 1
fi

if [ -n "$JAVA_HOME" ]; then
    JAVACMD=$JAVA_HOME/bin/java
    [ -x "$JAVACMD" ] || { echo "JAVA_HOME غلط: $JAVA_HOME" >&2; exit 1; }
else
    JAVACMD=$(command -v java) || { echo "ما لقيت java. حدد JAVA_HOME (مثلاً JBR تبع Android Studio)." >&2; exit 1; }
fi

# shellcheck disable=SC2086
exec "$JAVACMD" -Xmx64m -Xms64m $JAVA_OPTS $GRADLE_OPTS \
    "-Dorg.gradle.appname=gradlew" \
    -classpath "$CLASSPATH" org.gradle.wrapper.GradleWrapperMain "$@"
