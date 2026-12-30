#!/usr/bin/env bash
# Publish prebuilt files without transferring Android signing keys to CI.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
version=v$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)
[[ "$version" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]
test -z "$(git status --porcelain)"
test "$(git branch --show-current)" = main
dest=$(mktemp -d)
apk=CreatorCamera-$version.apk
exe=CreatorMonitor-$version.exe
cp "${1:?Pass the absolute build directory}/$apk" "$1/$exe" "$dest/"
unzip -p "$dest/$apk" assets/LICENSE | cmp - LICENSE
cp -r LICENSE THIRD_PARTY_NOTICES.md licenses "$dest/"
mkdir -p "$dest/.github/workflows"
cp .github/workflows/publish.yml "$dest/.github/workflows/"
mkdir -p "$dest/tests/monitor"
cp tests/monitor/ConnectButtonTest.cs "$dest/tests/monitor/"
url=$(git remote get-url origin)
(
  cd "$dest"
  zip -q "CreatorCamera-$version.zip" "$apk" LICENSE THIRD_PARTY_NOTICES.md licenses/*.txt
  zip -q "CreatorMonitor-Windows-$version.zip" "$exe" LICENSE THIRD_PARTY_NOTICES.md licenses/*.txt
  sha256sum "$apk" "$exe" *.zip > SHA256SUMS.txt
  git init -q
  git add .github tests/monitor/ConnectButtonTest.cs *.zip *.apk *.exe SHA256SUMS.txt LICENSE THIRD_PARTY_NOTICES.md licenses
  git -c user.name='Creator Camera' -c user.email='noreply@github.com' commit -qm "Publish $version"
)
git push origin main
gh release create "$version" --draft --target "$(git rev-parse HEAD)" --title "Creator Camera $version" --notes "${2:?Supply release notes}"
git -C "$dest" push "$url" "HEAD:refs/heads/builds/$version"
echo "Check GitHub Actions for the upload and publication result."
