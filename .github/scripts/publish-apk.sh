#!/usr/bin/env bash
set -euo pipefail

tag="v$VERSION"
commit=$(git rev-parse HEAD)
apk="paperflight-assist-$VERSION-debug.apk"
if [[ "$GITHUB_REF" == refs/tags/* && "$GITHUB_REF" != "refs/tags/$tag" ]]; then
  echo "::error::Tag $GITHUB_REF does not match the APK version $tag."
  exit 1
fi

# Check for an existing Release before creating a tag on a default-branch build.
# Report authentication and network errors instead of treating them as a new version.
error_file="$RUNNER_TEMP/release-lookup.err"
if release=$(gh release view "$tag" --json isDraft,targetCommitish,body 2>"$error_file"); then
  if [[ $(jq -r .isDraft <<< "$release") == false ]]; then
    echo "Release $tag is already published."
    exit 0
  fi
  if ! jq -e --arg sha "$commit" '
      .targetCommitish == $sha and (.body | contains("<!-- paperflight-android-ci -->"))
      ' <<< "$release" >/dev/null; then
    echo "::error::A different draft already exists for $tag. Review it in GitHub Releases."
    exit 1
  fi
else
  if ! grep -Eiq 'release not found|HTTP 404' "$error_file"; then
    cat "$error_file" >&2
    exit 1
  fi
  release=""
fi

if git show-ref --verify --quiet "refs/tags/$tag"; then
  if [[ $(git rev-parse "refs/tags/$tag^{commit}") != "$commit" ]]; then
    echo "::error::Existing tag $tag points to another commit. Re-run Android CI for that tag."
    exit 1
  fi
fi

cd "$RUNNER_TEMP/paperflight-apk"
cp app-debug.apk "$apk"
sha256sum "$apk" > "$apk.sha256"
if [[ -z "$release" ]]; then
  cat > "$RUNNER_TEMP/release-notes.md" <<'NOTES'
下载下方的 APK 安装到 Android 手机。此安装包采用 GitHub Actions 运行器生成的调试签名。与其他构建签名不同时，Android 会拒绝覆盖安装。

`.sha256` 文件可用于核对下载的 APK。

<!-- paperflight-android-ci -->
NOTES
  gh release create "$tag" --target "$commit" --draft --title "纸飞机助手 $tag" \
    --notes-file "$RUNNER_TEMP/release-notes.md"
fi
# A failed upload leaves a draft. A retry replaces files only in that draft.
gh release upload "$tag" "$apk" "$apk.sha256" --clobber
gh release edit "$tag" --draft=false
