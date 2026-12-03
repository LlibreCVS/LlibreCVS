#!/usr/bin/env bash
# Mirrors the private repository into the public one. Run from Git Bash inside the private repository:
#
#   bash tools/mirror-public.sh --public <public-repo> [--since <private-commit>] [--dry-run] [--align]
#                               [--tag vX.Y.Z] [--push]
#
# Replays, oldest first, every non-merge commit of the private `main` after the sync point (the private ref
# refs/mirror/public, or --since) onto the public `main`, without the private development files. Each replayed
# commit is authored and committed by librecvs at the original author date, and its message loses the
# Co-Authored-By trailers; a commit left with no public change is skipped. The commits are built in the private
# repository (3-way patches applied to a temporary index, so no working copy is touched); the public `main`
# fast-forwards to them only when the resulting tree equals the private `main` tree without the private files.
# Then the sync point moves to the private `main`.
#
#   --since <commit>  the last private commit already in the public repository (first run, or to override)
#   --dry-run         report what would be mirrored; change nothing
#   --align           when the trees differ, add one commit that makes the public tree equal instead of failing
#   --tag vX.Y.Z      create the annotated tag vX.Y.Z ("LibreCVS X.Y.Z", tagger librecvs) on the new public main
#   --push            push the public main and the tag of this run (nothing else) to the public origin
set -Eeuo pipefail
trap 'echo "mirror-public: failed at line $LINENO: $BASH_COMMAND" >&2' ERR

NAME=librecvs
EMAIL=librecvs@users.noreply.github.com
SYNC_REF=refs/mirror/public
HEAD_REF=refs/mirror/public-head
NEXT_REF=refs/mirror/public-next
# Paths that never leave the private repository.
EXCLUDED=(openspec .claude .agents .superpowers CLAUDE.md docs/state.md docs/guide)
PATHSPEC=(.)
for p in "${EXCLUDED[@]}"; do PATHSPEC+=(":(exclude)$p"); done

die() { echo "mirror-public: $*" >&2; exit 1; }

PUB= SINCE= DRY=0 ALIGN=0 TAG= PUSH=0
while [ $# -gt 0 ]; do
    case $1 in
        --public) PUB=${2:?--public needs a directory}; shift 2 ;;
        --since) SINCE=${2:?--since needs a commit}; shift 2 ;;
        --dry-run) DRY=1; shift ;;
        --align) ALIGN=1; shift ;;
        --tag) TAG=${2:?--tag needs a name}; shift 2 ;;
        --push) PUSH=1; shift ;;
        *) die "unknown option $1" ;;
    esac
done
[ -n "$PUB" ] || die "--public <public-repo> is required"

PRIV=$(git rev-parse --show-toplevel)
SRC=$(git rev-parse --verify -q 'main^{commit}') || die "the private repository has no main branch"
git -C "$PUB" rev-parse --git-dir > /dev/null 2>&1 || die "$PUB is not a git repository"
[ "$(git -C "$PUB" symbolic-ref -q --short HEAD)" = main ] || die "$PUB is not on its main branch"
[ -z "$(git -C "$PUB" status --porcelain --untracked-files=no)" ] || die "$PUB has uncommitted changes"

if [ -n "$SINCE" ]; then
    BASE=$(git rev-parse --verify -q "$SINCE^{commit}") || die "--since $SINCE is not a commit"
else
    BASE=$(git rev-parse --verify -q "$SYNC_REF") ||
        die "no sync point $SYNC_REF: run with --since <last private commit already in the public repository>"
fi

if [ -n "$TAG" ]; then
    [[ $TAG =~ ^v([0-9]+\.[0-9]+\.[0-9]+)$ ]] || die "--tag $TAG is not vX.Y.Z"
    VERSION=${BASH_REMATCH[1]}
    ! git -C "$PUB" rev-parse --verify -q "refs/tags/$TAG" > /dev/null || die "tag $TAG already exists in $PUB"
fi

TMP=$(mktemp -d)
cleanup() {
    rm -rf "$TMP"
    git -C "$PRIV" update-ref -d "$HEAD_REF" 2> /dev/null || true
    git -C "$PRIV" update-ref -d "$NEXT_REF" 2> /dev/null || true
}
trap cleanup EXIT

# The public history comes into the private repository (it holds nothing private), so the 3-way merges see
# both sides' files and the public repository later fetches only the new mirrored commits.
git fetch -q --no-tags "$PUB" "+refs/heads/main:$HEAD_REF"
PUBHEAD=$(git rev-parse "$HEAD_REF")
export GIT_INDEX_FILE="$TMP/index"
git read-tree "$PUBHEAD"

# Prints the commit made from the given tree on top of $TIP with the message on stdin, by librecvs at $1.
make_commit() {
    GIT_AUTHOR_NAME=$NAME GIT_AUTHOR_EMAIL=$EMAIL GIT_AUTHOR_DATE=$1 \
        GIT_COMMITTER_NAME=$NAME GIT_COMMITTER_EMAIL=$EMAIL GIT_COMMITTER_DATE=$1 \
        git commit-tree "$2" -p "$TIP"
}

TIP=$PUBHEAD
mirrored=0
skipped=0
while read -r c; do
    [ -n "$c" ] || continue
    subject=$(git log -1 --format=%s "$c")
    short=$(git rev-parse --short "$c")
    # -r: without it an excluded file inside a mirrored directory (docs/state.md) counts as a change of docs/.
    if [ -z "$(git diff-tree -r --name-only "$c^" "$c" -- "${PATHSPEC[@]}")" ]; then
        echo "skip   $short $subject (private files only)"
        skipped=$((skipped + 1))
        continue
    fi
    git diff-tree -p --binary --full-index "$c^" "$c" -- "${PATHSPEC[@]}" > "$TMP/patch"
    if ! git apply --cached --3way "$TMP/patch" > "$TMP/apply.log" 2>&1 || [ -n "$(git ls-files -u)" ]; then
        cat "$TMP/apply.log" >&2
        die "commit $short \"$subject\" does not apply to the public tree; nothing was changed"
    fi
    tree=$(git write-tree)
    if [ "$tree" = "$(git rev-parse "$TIP^{tree}")" ]; then
        echo "skip   $short $subject (already in the public tree)"
        skipped=$((skipped + 1))
        continue
    fi
    git log -1 --format=%B "$c" | grep -v -i '^Co-Authored-By:' | git stripspace > "$TMP/msg"
    TIP=$(make_commit "$(git log -1 --format=%ad --date=raw "$c")" "$tree" < "$TMP/msg")
    echo "mirror $short $subject"
    mirrored=$((mirrored + 1))
done < <(git rev-list --reverse --no-merges "$BASE..$SRC")

# The public tree must equal the private main tree without the private files.
export GIT_INDEX_FILE="$TMP/expected"
git read-tree "$SRC"
# -f: this index is not the working copy's, so its entries never match the files on disk.
git rm -r -q -f --cached --ignore-unmatch -- "${EXCLUDED[@]}" > /dev/null
EXPECTED=$(git write-tree)
unset GIT_INDEX_FILE
if [ "$EXPECTED" != "$(git rev-parse "$TIP^{tree}")" ]; then
    if [ "$ALIGN" -eq 0 ]; then
        echo "The public tree would differ from the private one in:" >&2
        git diff --name-only "$TIP" "$EXPECTED" | sed 's/^/  /' >&2
        die "nothing was changed; rerun with --align to add a commit that makes them equal"
    fi
    echo "chore: align the public tree with the private repository" > "$TMP/msg"
    TIP=$(make_commit "$(date +%s) +0000" "$EXPECTED" < "$TMP/msg")
    echo "align  the public tree with the private repository"
    mirrored=$((mirrored + 1))
fi

echo "$mirrored commit(s) to mirror, $skipped skipped"
if [ "$DRY" -eq 1 ]; then
    echo "dry run: the public repository and $SYNC_REF are unchanged"
    exit 0
fi

if [ "$TIP" != "$PUBHEAD" ]; then
    git update-ref "$NEXT_REF" "$TIP"
    git -C "$PUB" fetch -q --no-tags "$PRIV" "$NEXT_REF"
    git -C "$PUB" merge -q --ff-only FETCH_HEAD
fi
git update-ref "$SYNC_REF" "$SRC"
echo "public main is $(git -C "$PUB" rev-parse --short main); $SYNC_REF is $(git rev-parse --short "$SRC")"

if [ -n "$TAG" ]; then
    git -C "$PUB" -c user.name=$NAME -c user.email=$EMAIL tag -a "$TAG" -m "LibreCVS $VERSION" main
    echo "tagged $TAG"
fi
if [ "$PUSH" -eq 1 ]; then
    git -C "$PUB" push origin refs/heads/main:refs/heads/main ${TAG:+"refs/tags/$TAG:refs/tags/$TAG"}
else
    echo "not pushed (use --push)"
fi
