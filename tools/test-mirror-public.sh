#!/usr/bin/env bash
# Check of tools/mirror-public.sh against throwaway repositories (a private one, a public one and its bare
# origin, all in a temporary directory). Run from Git Bash: bash tools/test-mirror-public.sh
# Each case is named after a scenario of the public-mirror capability.
set -u

SCRIPT="$(cd "$(dirname "$0")" && pwd)/mirror-public.sh"
ROOT=$(mktemp -d)
trap '[ -n "${KEEP:-}" ] || rm -rf "$ROOT"' EXIT
LIBRE='librecvs <librecvs@users.noreply.github.com>'
passed=0
failed=0

fail() { echo "assertion failed: $*" >&2; return 1; }
eq() { [ "$1" = "$2" ] || fail "expected [$2], got [$1]${3:+ ($3)}"; }

# Writes the given files (name=content) in the private repository and commits them.
pcommit() {
    local msg=$1; shift
    local kv
    for kv in "$@"; do
        mkdir -p "$W/private/$(dirname "${kv%%=*}")"
        printf '%s\n' "${kv#*=}" > "$W/private/${kv%%=*}"
        git -C "$W/private" add -- "${kv%%=*}"
    done
    git -C "$W/private" commit -q -m "$msg"
}

# Commits files in the public repository as its own divergent change.
pubcommit() {
    local kv=$1
    printf '%s\n' "${kv#*=}" > "$W/public/${kv%%=*}"
    git -C "$W/public" add -- "${kv%%=*}"
    git -C "$W/public" commit -q -m "public change"
}

# A private repository whose first commit is mirrored, a public repository holding that commit's mirrored files,
# and the public repository's bare origin.
setup() {
    W="$ROOT/$1"
    mkdir -p "$W"
    git init -q -b main "$W/private"
    git -C "$W/private" config user.name Dev
    git -C "$W/private" config user.email dev@example.com
    pcommit "initial" "src/A.kt=line A" "README.md=readme" "openspec/p.md=spec" "CLAUDE.md=agent"
    git -C "$W/private" update-ref refs/mirror/public main
    git init -q -b main "$W/public"
    git -C "$W/public" config user.name librecvs
    git -C "$W/public" config user.email librecvs@users.noreply.github.com
    mkdir -p "$W/public/src"
    cp "$W/private/src/A.kt" "$W/public/src/A.kt"
    cp "$W/private/README.md" "$W/public/README.md"
    git -C "$W/public" add -A
    git -C "$W/public" commit -q -m "initial"
    git init -q --bare -b main "$W/origin.git"
    git -C "$W/public" remote add origin "$W/origin.git"
    git -C "$W/public" push -q origin main
}

mirror() { (cd "$W/private" && bash "$SCRIPT" --public "$W/public" "$@"); }
pubhead() { git -C "$W/public" rev-parse main; }
syncpoint() { git -C "$W/private" rev-parse refs/mirror/public; }

run_case() {
    local name=$1 rc
    # A plain statement, not part of `if`, `||` or `&&`: there errexit would be ignored inside the case and a
    # failing step would not end it.
    ( set -e; "case_${name// /_}" ) > "$ROOT/case.log" 2>&1
    rc=$?
    if [ "$rc" -eq 0 ]; then
        echo "PASS $name"
        passed=$((passed + 1))
    else
        echo "FAIL $name"
        sed 's/^/    /' "$ROOT/case.log" | tail -40
        failed=$((failed + 1))
    fi
}

case_commits_replayed_filtered() {
    setup filtered
    GIT_AUTHOR_DATE="2026-11-26T23:24:25-0800" GIT_COMMITTER_DATE="2026-11-27T10:00:00+0300" \
        pcommit "$(printf 'feat: change A\n\nBody line.\n\nCo-Authored-By: Bot <bot@example.com>')" \
        "src/A.kt=line A2" "openspec/x.md=private"
    local before; before=$(pubhead)
    mirror
    eq "$(git -C "$W/public" rev-list --count "$before"..main)" 1 "new public commits"
    eq "$(git -C "$W/public" show --name-only --format= main)" "src/A.kt" "changed files"
    eq "$(git -C "$W/public" log -1 --format='%an <%ae>' main)" "$LIBRE" author
    eq "$(git -C "$W/public" log -1 --format='%cn <%ce>' main)" "$LIBRE" committer
    local date; date=$(git -C "$W/private" log -1 --format='%ad' --date=raw main)
    eq "$date" "1795764265 -0800" "private author date"
    eq "$(git -C "$W/public" log -1 --format='%ad' --date=raw main)" "$date" "author date"
    eq "$(git -C "$W/public" log -1 --format='%cd' --date=raw main)" "$date" "committer date"
    eq "$(git -C "$W/public" log -1 --format='%B' main | git stripspace)" "$(printf 'feat: change A\n\nBody line.')" message
    eq "$(cat "$W/public/src/A.kt")" "line A2" "working tree"
}

case_private-only_commit_skipped() {
    setup skipped
    pcommit "chore: private files" ".claude/s.json=x" "CLAUDE.md=agent2" "docs/state.md=state" \
        ".agents/a.md=a" ".superpowers/l.md=l" "openspec/y.md=y" "docs/guide/g.html=guide"
    local before; before=$(pubhead)
    local out; out=$(mirror)
    echo "$out"
    eq "$(pubhead)" "$before" "public main"
    echo "$out" | grep -q "skip.*chore: private files" || fail "no skip line"
    eq "$(syncpoint)" "$(git -C "$W/private" rev-parse main)" "sync point"
}

case_merge_commit_not_replayed() {
    setup merge
    git -C "$W/private" checkout -q -b feature
    pcommit "feat: B" "src/B.kt=line B"
    git -C "$W/private" checkout -q main
    pcommit "feat: A on main" "src/A.kt=line A3"
    git -C "$W/private" merge -q --no-ff -m "Merge branch 'feature'" feature
    local before; before=$(pubhead)
    mirror
    eq "$(git -C "$W/public" log --format=%s "$before"..main | sort | tr '\n' '|')" "feat: A on main|feat: B|" subjects
    eq "$(git -C "$W/public" rev-list --merges --count main)" 0 "merge commits"
}

case_conflicting_branch_folded() {
    setup fold
    git -C "$W/private" checkout -q -b b1
    pcommit "feat: b1 edits A" "src/A.kt=line b1"
    git -C "$W/private" checkout -q main
    git -C "$W/private" checkout -q -b b2
    pcommit "feat: b2 adds C" "src/C.kt=line C"
    pcommit "feat: b2 edits A" "src/A.kt=line b2"
    git -C "$W/private" checkout -q main
    git -C "$W/private" merge -q --no-ff -m "Merge branch 'b1'" b1
    git -C "$W/private" merge -q --no-ff -m "Merge branch 'b2'" b2 > /dev/null 2>&1 || true
    pcommit "Merge branch 'b2'" "src/A.kt=line merged"
    eq "$(git -C "$W/private" rev-list --count --merges main)" 2 "private merges"
    local before; before=$(pubhead)
    local out; out=$(mirror --dry-run)
    echo "$out"
    echo "$out" | grep -q "^fold .*Merge branch 'b2'" || fail "no fold line"
    eq "$(pubhead)" "$before" "dry run"
    mirror
    eq "$(git -C "$W/public" log --reverse --format=%s "$before"..main | tr '\n' '|')" \
        "feat: b1 edits A|Merge branch 'b2'|" subjects
    local body; body=$(git -C "$W/public" log -1 --format=%B main)
    echo "$body" | grep -q "feat: b2 adds C" || fail "folded subject C missing"
    echo "$body" | grep -q "feat: b2 edits A" || fail "folded subject A missing"
    eq "$(git -C "$W/public" log -1 --format='%an <%ae>|%cn <%ce>' main)" "$LIBRE|$LIBRE" "fold author"
    eq "$(git -C "$W/public" log -1 --format=%ad --date=raw main)" \
        "$(git -C "$W/private" log -1 --format=%ad --date=raw main)" "fold date"
    eq "$(cat "$W/public/src/A.kt")" "line merged" "A.kt"
    eq "$(cat "$W/public/src/C.kt")" "line C" "C.kt"
    eq "$(syncpoint)" "$(git -C "$W/private" rev-parse main)" "sync point"
}

case_merge_resolution_carried() {
    setup resolution
    git -C "$W/private" checkout -q -b feature
    pcommit "feat: B" "src/B.kt=line B"
    git -C "$W/private" checkout -q main
    git -C "$W/private" merge -q --no-ff --no-commit feature
    pcommit "Merge branch 'feature'" "src/A.kt=line from the merge"
    eq "$(git -C "$W/private" rev-list --count --merges main)" 1 "private merges"
    local before; before=$(pubhead)
    mirror
    eq "$(git -C "$W/public" log --reverse --format=%s "$before"..main | tr '\n' '|')" \
        "feat: B|Merge branch 'feature'|" subjects
    eq "$(git -C "$W/public" show --name-only --format= main)" "src/A.kt" "resolution files"
    eq "$(cat "$W/public/src/A.kt")" "line from the merge" "A.kt"
    eq "$(cat "$W/public/src/B.kt")" "line B" "B.kt"
}

case_dry_run_changes_nothing() {
    setup dryrun
    pcommit "feat: dry" "src/A.kt=dry"
    local before sp; before=$(pubhead); sp=$(syncpoint)
    local out; out=$(mirror --dry-run)
    echo "$out"
    echo "$out" | grep -q "mirror.*feat: dry" || fail "no mirror line"
    eq "$(pubhead)" "$before" "public main"
    eq "$(syncpoint)" "$sp" "sync point"
}

case_sync_point_advances() {
    setup advance
    pcommit "feat: one" "src/A.kt=one"
    mirror
    eq "$(syncpoint)" "$(git -C "$W/private" rev-parse main)" "sync point"
    local after; after=$(pubhead)
    mirror
    eq "$(pubhead)" "$after" "second run"
}

case_missing_sync_point_refused() {
    setup nosync
    git -C "$W/private" update-ref -d refs/mirror/public
    pcommit "feat: two" "src/A.kt=two"
    local before; before=$(pubhead)
    local out rc=0; out=$(mirror 2>&1) || rc=$?
    echo "$out"
    [ "$rc" -ne 0 ] || fail "exit code 0"
    echo "$out" | grep -q -- "--since" || fail "no --since hint"
    eq "$(pubhead)" "$before" "public main"
}

case_diverged_tree_refused() {
    setup diverged
    pubcommit "README.md=public readme"
    pcommit "feat: three" "src/A.kt=three"
    local before sp; before=$(pubhead); sp=$(syncpoint)
    local out rc=0; out=$(mirror 2>&1) || rc=$?
    echo "$out"
    [ "$rc" -ne 0 ] || fail "exit code 0"
    echo "$out" | grep -q "README.md" || fail "file not named"
    eq "$(pubhead)" "$before" "public main"
    eq "$(syncpoint)" "$sp" "sync point"
}

case_align_commit_added() {
    setup align
    pubcommit "README.md=public readme"
    pcommit "feat: three" "src/A.kt=three"
    mirror --align
    eq "$(git -C "$W/public" log -1 --format='%an <%ae>' main)" "$LIBRE" "align author"
    eq "$(cat "$W/public/README.md")" "readme" "README"
    eq "$(cat "$W/public/src/A.kt")" "three" "A.kt"
    eq "$(syncpoint)" "$(git -C "$W/private" rev-parse main)" "sync point"
}

case_conflicting_commit_refused() {
    setup conflict
    pubcommit "src/A.kt=public line"
    pcommit "feat: clash" "src/A.kt=private line"
    local before sp; before=$(pubhead); sp=$(syncpoint)
    local out rc=0; out=$(mirror 2>&1) || rc=$?
    echo "$out"
    [ "$rc" -ne 0 ] || fail "exit code 0"
    echo "$out" | grep -q "feat: clash" || fail "commit not named"
    eq "$(pubhead)" "$before" "public main"
    eq "$(syncpoint)" "$sp" "sync point"
    eq "$(git -C "$W/public" status --porcelain)" "" "public working tree"
}

case_drifted_change_aligned() {
    setup drift
    pubcommit "src/A.kt=public line"
    pubcommit "README.md=public readme"
    pcommit "feat: clash" "src/A.kt=private line"
    git -C "$W/private" checkout -q -b feature
    pcommit "docs: readme" "README.md=private readme"
    git -C "$W/private" checkout -q main
    git -C "$W/private" merge -q --no-ff -m "Merge branch 'feature'" feature
    local before; before=$(pubhead)
    local out; out=$(mirror --align)
    echo "$out"
    echo "$out" | grep -q "^mirror .*feat: clash (aligned: src/A.kt)" || fail "no aligned mirror line"
    echo "$out" | grep -q "^fold .*Merge branch 'feature'.*(aligned: README.md)" || fail "no aligned fold line"
    eq "$(git -C "$W/public" log --reverse --format=%s "$before"..main | tr '\n' '|')" \
        "feat: clash|Merge branch 'feature'|" subjects
    eq "$(cat "$W/public/src/A.kt")" "private line" "A.kt"
    eq "$(cat "$W/public/README.md")" "private readme" "README"
}

case_release_tag_created() {
    setup tag
    pcommit "build: release" "src/A.kt=release"
    mirror --tag v1.2.3
    eq "$(git -C "$W/public" cat-file -t v1.2.3)" tag "tag type"
    eq "$(git -C "$W/public" rev-parse 'v1.2.3^{commit}')" "$(pubhead)" "tagged commit"
    eq "$(git -C "$W/public" for-each-ref --format='%(taggername) %(taggeremail)' refs/tags/v1.2.3)" "$LIBRE" tagger
    eq "$(git -C "$W/public" for-each-ref --format='%(contents)' refs/tags/v1.2.3 | git stripspace)" "LibreCVS 1.2.3" "tag message"
}

case_existing_tag_refused() {
    setup tagexists
    git -C "$W/public" tag -a v1.2.3 -m old
    pcommit "build: release" "src/A.kt=release"
    local before; before=$(pubhead)
    local out rc=0; out=$(mirror --tag v1.2.3 2>&1) || rc=$?
    echo "$out"
    [ "$rc" -ne 0 ] || fail "exit code 0"
    echo "$out" | grep -q "v1.2.3" || fail "tag not named"
    eq "$(pubhead)" "$before" "public main"
}

case_no_push_without_flag() {
    setup nopush
    local origin; origin=$(git -C "$W/origin.git" rev-parse main)
    pcommit "build: release" "src/A.kt=release"
    mirror --tag v1.2.3
    eq "$(git -C "$W/origin.git" rev-parse main)" "$origin" "origin main"
    eq "$(git -C "$W/origin.git" tag -l)" "" "origin tags"
}

case_push_sends_main_and_the_new_tag_only() {
    setup push
    git -C "$W/public" tag -a v0.0.1 -m old
    pcommit "build: release" "src/A.kt=release"
    mirror --tag v1.2.3 --push
    eq "$(git -C "$W/origin.git" rev-parse main)" "$(pubhead)" "origin main"
    eq "$(git -C "$W/origin.git" tag -l)" "v1.2.3" "origin tags"
}

case_private_gitignore_not_mirrored() {
    setup gitignore
    # The private .gitignore is already mirrored up to here; the public one is its own.
    pcommit "chore: private ignores" ".gitignore=build/"
    git -C "$W/private" update-ref refs/mirror/public main
    pubcommit ".gitignore=out/"
    local before; before=$(pubhead)
    pcommit "feat: change A" "src/A.kt=line B" ".gitignore=build/
.superpowers/"
    local out; out=$(mirror --align)
    echo "$out"
    if echo "$out" | grep -q '^align'; then fail "align commit made"; fi
    eq "$(git -C "$W/public" rev-list --count "$before..main")" 1 "new public commits"
    eq "$(git -C "$W/public" diff-tree --no-commit-id --name-only -r main)" "src/A.kt" "changed files"
    eq "$(git -C "$W/public" show main:.gitignore)" "out/" "public .gitignore"
}

ONLY=${ONLY:-}
for c in "commits replayed filtered" "private-only commit skipped" "merge commit not replayed" \
    "conflicting branch folded" "merge resolution carried" "dry run changes nothing" "sync point advances" "missing sync point refused" "diverged tree refused" \
    "align commit added" "conflicting commit refused" "drifted change aligned" "release tag created" "existing tag refused" \
    "no push without flag" "push sends main and the new tag only" "private gitignore not mirrored"; do
    [ -z "$ONLY" ] || [ "$ONLY" = "$c" ] || continue
    run_case "$c"
done
echo "passed: $passed, failed: $failed"
[ "$failed" -eq 0 ]
