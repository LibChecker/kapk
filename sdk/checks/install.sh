#!/bin/sh
# Run after packJsSdk and fixtures/generate.sh. Optionally pass a generated test.apks.
set -eu
dir=$(mktemp -d "$PWD/build/kapk-consumer.XXXXXXXX")
cp sdk/checks/consumer.mts sdk/checks/consumer.mjs "$dir/"
echo '{"name":"sdk-consumer","private":true,"type":"module"}' > "$dir/package.json"
npm install --prefix "$dir" --ignore-scripts --offline --no-audit --no-fund \
    "$PWD/build/libchecker-kapk-0.0.0-dev.tgz"
build/js/node_modules/.bin/tsc --strict --noEmit --target es2022 --module nodenext "$dir/consumer.mts"
node "$dir/consumer.mjs" build/fixtures/base.apk "$@"
