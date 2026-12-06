#!/bin/sh
# بينزّل gradle-wrapper.jar الرسمي لـ Gradle 8.7 وبيتحقق من SHA-256 المنشور على gradle.org
set -e
V=8.7
DIR=$(cd "$(dirname "$0")" && pwd -P)
DEST=$DIR/gradle/wrapper/gradle-wrapper.jar
EXPECTED=$(curl -fsSL "https://services.gradle.org/distributions/gradle-$V-wrapper.jar.sha256" | tr -d '[:space:]')
curl -fsSL -o "$DEST.download" "https://raw.githubusercontent.com/gradle/gradle/v$V.0/gradle/wrapper/gradle-wrapper.jar"
ACTUAL=$(sha256sum "$DEST.download" 2>/dev/null | cut -d' ' -f1 || shasum -a 256 "$DEST.download" | cut -d' ' -f1)
[ "$ACTUAL" = "$EXPECTED" ] || { rm -f "$DEST.download"; echo "Checksum mismatch: $ACTUAL != $EXPECTED" >&2; exit 1; }
mv "$DEST.download" "$DEST"
echo "OK: gradle-wrapper.jar verified ($ACTUAL)"
