#!/usr/bin/env bash
# Publish prebuilt files without transferring Android signing keys to CI.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
version=v$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)
[[ "$version" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]
test -z "$(git status --porcelain)"
test "$(git branch --show-current)" = main
branch="builds/$version"
case "${3:-}" in
  --android-only) branch="builds/android-$version" ;;
  --monitor-test) version="$version-test"; branch="builds/$version" ;;
  "") ;;
  *) printf 'Unknown option %s\n' "$3" >&2; exit 1 ;;
esac
dest=$(mktemp -d)
apk=CreatorCamera-$version.apk
exe=CreatorMonitor-$version.exe
cp "${1:?Pass the absolute build directory}/$apk" "$dest/"
if [[ "$branch" == builds/v* ]]; then cp "$1/$exe" "$dest/"; fi
unzip -p "$dest/$apk" assets/LICENSE | cmp - LICENSE
cp -r LICENSE THIRD_PARTY_NOTICES.md licenses "$dest/"
mkdir -p "$dest/.github/workflows"
cp .github/workflows/publish.yml "$dest/.github/workflows/"
mkdir -p "$dest/tests/monitor"
mkdir -p "$dest/tests/android"
cp tests/android/{studio_layout.py,check_release.sh} "$dest/tests/android/"
if [[ "$branch" == builds/v* ]]; then
  cp tests/monitor/ConnectButtonTest.cs "$dest/tests/monitor/"
  cp windows/{blur_editor,first_cut,setup_blur}.py "$dest/"
fi
url=$(git remote get-url origin)
(
  cd "$dest"
  zip -q "CreatorCamera-$version.zip" "$apk" LICENSE THIRD_PARTY_NOTICES.md licenses/*.txt
  if [[ -f "$exe" ]]; then
    zip -q "CreatorMonitor-Windows-$version.zip" "$exe" blur_editor.py first_cut.py setup_blur.py LICENSE THIRD_PARTY_NOTICES.md licenses/*.txt
  fi
  sha256sum "$apk" *.zip > SHA256SUMS.txt
  if [[ -f "$exe" ]]; then sha256sum "$exe" >> SHA256SUMS.txt; fi
  git init -q
  git add .

  git -c user.name='Creator Camera' -c user.email='noreply@github.com' commit -qm "Publish $version"
)
git push origin main
gh release create "$version" --draft --target "$(git rev-parse HEAD)" --title "Creator Camera $version" --notes "${2:?Supply release notes}"
git -C "$dest" push "$url" "HEAD:refs/heads/$branch"
echo "Check GitHub Actions for the upload and publication result."
