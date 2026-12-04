#!/usr/bin/env bash
# Mirrors the private repository into the public one. Run from Git Bash inside the private repository:
#
#   bash tools/mirror-public.sh --public <public-repo> [--since <private-commit>] [--dry-run] [--align]
#                               [--tag vX.Y.Z] [--push]
#
# Walks, oldest first, the first-parent line of the private `main` after the sync point (the private ref
# refs/mirror/public, or --since) and replays it onto the public `main`, without the private development files.
# A non-merge commit replays its own change. A merge replays the non-merge commits it brings in, oldest first
# (parallel branches thus stay whole instead of interleaving by date), then adds one commit with the merge's
# message when its own change (against its first parent: the conflict resolution) adds more; when one of those
# commits does not apply, the branch is folded into one commit with the merge's own change, its message listing
# the folded subjects. Each replayed commit is authored and committed by librecvs at the original author date
# (the merge's for a resolution or fold), and its message loses the Co-Authored-By trailers; a commit left with no
# public change is skipped. The commits are built in the private
# repository (3-way patches applied to a temporary index, so no working copy is touched); the public `main`
# fast-forwards to them only when the resulting tree equals the private `main` tree without the private files
# (the public repository keeps its own .gitignore).
# Then the sync point moves to the private `main`.
#
#   --since <commit>  the last private commit already in the public repository (first run, or to override)
#   --dry-run         report what would be mirrored; change nothing
#   --align           when the trees differ, add one commit that makes the public tree equal instead of failing;
#                     a first-parent change that does not apply to a drifted public file takes the private file
#   --tag vX.Y.Z      create the annotated tag vX.Y.Z ("LibreCVS X.Y.Z", tagger librecvs) on the new public main
#   --push            push the public main and the tag of this run (nothing else) to the public origin
set -Eeuo pipefail
trap 'echo "mirror-public: failed at line $LINENO: $BASH_COMMAND" >&2' ERR

NAME=librecvs
EMAIL=librecvs@users.noreply.github.com
SYNC_REF=refs/mirror/public
HEAD_REF=refs/mirror/public-head
NEXT_REF=refs/mirror/public-next
# Paths that never leave the private repository. The public repository keeps its own .gitignore: the private one
# is never carried, and the tree check takes the public file as it is (PUBLIC_OWN).
EXCLUDED=(openspec .claude .agents .superpowers CLAUDE.md docs/state.md docs/guide .gitignore)
PUBLIC_OWN=(.gitignore)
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
INDEX=$TMP/index
export GIT_INDEX_FILE=$INDEX
git read-tree "$PUBHEAD"

# Prints the commit made from the given tree on top of $TIP with the message on stdin, by librecvs at $1.
make_commit() {
    GIT_AUTHOR_NAME=$NAME GIT_AUTHOR_EMAIL=$EMAIL GIT_AUTHOR_DATE=$1 \
        GIT_COMMITTER_NAME=$NAME GIT_COMMITTER_EMAIL=$EMAIL GIT_COMMITTER_DATE=$1 \
        git commit-tree "$2" -p "$TIP"
}

# True when the private commit $2 changes a mirrored file against $1.
# -r: without it an excluded file inside a mirrored directory (docs/state.md) counts as a change of docs/.
public_change() { [ -n "$(git diff-tree -r --name-only "$1" "$2" -- "${PATHSPEC[@]}")" ]; }

# Applies the mirrored part of the private change $1 -> $2 to the index $GIT_INDEX_FILE (3-way); false when
# it does not apply cleanly.
apply_change() {
    public_change "$1" "$2" || return 0
    git diff-tree -p --binary --full-index "$1" "$2" -- "${PATHSPEC[@]}" > "$TMP/patch"
    git apply --cached --3way "$TMP/patch" > "$TMP/apply.log" 2>&1 && [ -z "$(git ls-files -u)" ]
}

# Applies the change $1 -> $2 like apply_change. When it does not apply and --align was given, the index goes
# back to the tree $3 and the change is applied file by file; a file whose change does not apply takes its
# content at $2 instead (its public copy had drifted; the final tree check would make it equal anyway), and
# ALIGNED names those files.
apply_or_align() {
    local paths p
    ALIGNED=
    apply_change "$1" "$2" && return 0
    [ "$ALIGN" -eq 1 ] || return 1
    git read-tree "$3"
    mapfile -t paths < <(git diff-tree -r --name-only "$1" "$2" -- "${PATHSPEC[@]}")
    for p in "${paths[@]}"; do
        git -C "$PRIV" diff-tree -p --binary --full-index "$1" "$2" -- ":(top,literal)$p" > "$TMP/patch"
        if ! git -C "$PRIV" apply --cached --3way "$TMP/patch" > "$TMP/apply.log" 2>&1 ||
            [ -n "$(git ls-files -u)" ]; then
            git -C "$PRIV" update-index --force-remove -- "$p"
            git -C "$PRIV" ls-tree --full-tree "$2" -- "$p" | git -C "$PRIV" update-index --index-info
            ALIGNED+=" $p"
        fi
    done
    ALIGNED=" (aligned:$ALIGNED)"
}

message_of() { git log -1 --format=%B "$1" | grep -v -i '^Co-Authored-By:' | git stripspace; }
date_of() { git log -1 --format=%ad --date=raw "$1"; }
say() { echo "$*" >> "$TMP/out"; }

# Replays the non-merge commit $1 onto $TIP through the index. Returns 1, leaving the index dirty and naming the
# commit in $CONFLICT, when its change does not apply; with $2 = first-parent, --align resolves that instead.
replay() {
    local c=$1 subject short tree
    subject=$(git log -1 --format=%s "$c")
    short=$(git rev-parse --short "$c")
    if ! public_change "$c^" "$c"; then
        say "skip   $short $subject (private files only)"
        skipped=$((skipped + 1))
        return 0
    fi
    local applied=0
    ALIGNED=
    if [ "${2:-}" = first-parent ]; then
        apply_or_align "$c^" "$c" "$(git rev-parse "$TIP^{tree}")" && applied=1
    else
        apply_change "$c^" "$c" && applied=1
    fi
    if [ "$applied" -eq 0 ]; then
        CONFLICT="$short \"$subject\""
        return 1
    fi
    tree=$(git write-tree)
    if [ "$tree" = "$(git rev-parse "$TIP^{tree}")" ]; then
        say "skip   $short $subject (already in the public tree)"
        skipped=$((skipped + 1))
        return 0
    fi
    message_of "$c" > "$TMP/msg"
    TIP=$(make_commit "$(date_of "$c")" "$tree" < "$TMP/msg")
    say "mirror $short $subject$ALIGNED"
    mirrored=$((mirrored + 1))
}

# Replays the merge $1 of the first-parent line: the non-merge commits it brings in, oldest first, then one commit
# with the merge's message for what its own change (against its first parent) adds beyond them. When one of them
# does not apply, the branch is folded into one commit with the merge's own change.
replay_merge() {
    local m=$1 subject short tip0 tree0 mirrored0=$mirrored skipped0=$skipped target commits c n
    subject=$(git log -1 --format=%s "$m")
    short=$(git rev-parse --short "$m")
    tip0=$TIP
    tree0=$(git rev-parse "$TIP^{tree}")
    # The target: the merge's own change applied to the public tree, in a scratch index.
    GIT_INDEX_FILE=$TMP/target
    git read-tree "$tree0"
    if ! apply_or_align "$m^1" "$m" "$tree0"; then
        cat "$TMP/apply.log" >&2
        die "merge $short \"$subject\" does not apply to the public tree; nothing was changed"
    fi
    target=$(git write-tree)
    local aligned=$ALIGNED
    GIT_INDEX_FILE=$INDEX
    commits=$(git rev-list --reverse --topo-order --no-merges "$m" --not "$m^1" "$BASE")
    CONFLICT=
    for c in $commits; do
        replay "$c" || break
    done
    if [ -n "$CONFLICT" ]; then
        TIP=$tip0 mirrored=$mirrored0 skipped=$skipped0
        : > "$TMP/out"
        n=$(echo "$commits" | grep -c .)
        if [ "$target" = "$tree0" ]; then
            git read-tree "$tree0"
            say "skip   $short $subject (a folded branch of $n commit(s) with no public change)"
            skipped=$((skipped + 1))
            return 0
        fi
        {
            message_of "$m"
            echo
            echo "Folded commits:"
            for c in $commits; do
                ! public_change "$c^" "$c" || git log -1 --format='- %s' "$c"
            done
        } > "$TMP/msg"
        TIP=$(make_commit "$(date_of "$m")" "$target" < "$TMP/msg")
        git read-tree "$target"
        say "fold   $short $subject ($n commit(s): $CONFLICT does not apply on its own)$aligned"
        mirrored=$((mirrored + 1))
        folds=$((folds + 1))
        folded=$((folded + n))
    elif [ "$(git write-tree)" != "$target" ]; then
        message_of "$m" > "$TMP/msg"
        TIP=$(make_commit "$(date_of "$m")" "$target" < "$TMP/msg")
        git read-tree "$target"
        say "merge  $short $subject (the merge's own changes)$aligned"
        mirrored=$((mirrored + 1))
    fi
}

TIP=$PUBHEAD
mirrored=0
skipped=0
folds=0
folded=0
: > "$TMP/out"
while read -r c; do
    [ -n "$c" ] || continue
    parents=$(git log -1 --format=%P "$c")
    if [ "${parents#* }" != "$parents" ]; then
        replay_merge "$c"
    elif ! replay "$c" first-parent; then
        cat "$TMP/out" "$TMP/apply.log" >&2
        die "commit $CONFLICT does not apply to the public tree; nothing was changed"
    fi
    cat "$TMP/out"
    : > "$TMP/out"
done < <(git rev-list --reverse --first-parent "$BASE..$SRC")

# The public tree must equal the private main tree without the private files, plus the public repository's own files.
export GIT_INDEX_FILE="$TMP/expected"
git read-tree "$SRC"
# -f: this index is not the working copy's, so its entries never match the files on disk.
git rm -r -q -f --cached --ignore-unmatch -- "${EXCLUDED[@]}" > /dev/null
git ls-tree --full-tree "$TIP" -- "${PUBLIC_OWN[@]}" | git update-index --index-info
EXPECTED=$(git write-tree)
unset GIT_INDEX_FILE
if [ "$EXPECTED" != "$(git rev-parse "$TIP^{tree}")" ]; then
    if [ "$ALIGN" -eq 0 ]; then
        echo "The public tree would differ from the private one in:" >&2
        git diff --name-only "$TIP" "$EXPECTED" | sed 's/^/  /' >&2
        die "nothing was changed; rerun with --align to add a commit that makes them equal"
    fi
    files=$(git diff --name-only "$TIP" "$EXPECTED" | tr '\n' ' ')
    echo "chore: align the public tree with the private repository" > "$TMP/msg"
    TIP=$(make_commit "$(date +%s) +0000" "$EXPECTED" < "$TMP/msg")
    echo "align  the public tree with the private repository (${files% })"
    mirrored=$((mirrored + 1))
fi

echo "$mirrored commit(s) to mirror, $skipped skipped, $folded folded into $folds of them"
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
