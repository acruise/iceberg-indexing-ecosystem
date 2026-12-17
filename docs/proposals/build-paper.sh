#!/usr/bin/env bash
# Builds stored-expressions-paper.pdf and stamps it with the commit of its source.
#
# The footnote on the title names the last commit that changed the paper's
# sources (.tex or .bib). A PDF cannot contain the hash of the commit that adds
# it, so the stamp matches the PDF's own commit only when the PDF is committed
# separately from, and after, the sources it was built from. If the sources
# have uncommitted changes, the footnote says so.
set -euo pipefail
cd "$(dirname "$0")"

paper=stored-expressions-paper
sources=("$paper.tex" "$paper.bib")
repo_url=https://github.com/acruise/iceberg-indexing-ecosystem
path_in_repo=docs/proposals/$paper.tex

commit=$(git log -1 --format=%H -- "${sources[@]}")
dirty=
if [ -n "$(git status --porcelain -- "${sources[@]}")" ]; then
  dirty=1
fi

{
  printf '\\newcommand{\\sourcecommit}{%s}\n' "$commit"
  printf '\\newcommand{\\sourcecommitshort}{%s}\n' "${commit:0:10}"
  printf '\\newcommand{\\sourceurl}{%s/blob/%s/%s}\n' "$repo_url" "$commit" "$path_in_repo"
  if [ -n "$dirty" ]; then
    printf '\\newcommand{\\sourcedirty}{1}\n'
  fi
} > "$paper.version.tex"

# The bibliography style lives in docs/notes, which is not published.
tectonic -Z search-path=../notes "$paper.tex"
