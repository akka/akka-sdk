#!/usr/bin/env bash
# Run `make markdown` after building the site.

# abort script if a command fails
set -euo pipefail

# The akka-cli rule skips the generated command pages and keeps only their index.
find target/site \
  -type d -name support -prune -o \
  -type d -name java -prune -o \
  -path "*/reference/cli/akka-cli/*" ! -name "index.html" -prune -o \
  -type d -path "*/reference/security-announcements" -prune -o \
  -type d -path "*/reference/release-notes" -prune -o \
  -type d -path "*/sdk/ask-akka" -prune -o \
  -type d -name _attachments -prune -o \
  -type d -name services -prune -o \
  -type d -name libraries -prune -o \
  -name "404.html" -prune -o \
  -name "*.adoc\[\].html" -prune -o \
  -type f -name "*.html" \
  -print0 | node docs/bin/markdown/convert.mjs

# replace numbered references in code snippets
# Only match callout numbers at end of line (preceded by space) to avoid
# breaking code arguments like Counter(0), ofSeconds(30), invoke(10)
if [[ "$OSTYPE" == "darwin"* ]]; then
  find target/site -type f -name "*.html.md" -print0 | xargs -0 sed -i '' -E 's/ \(([0-9]+)\)$/ \/\/ (\1)/g'
else
  find target/site -type f -name "*.html.md" -print0 | xargs -0 sed -i -E 's/ \(([0-9]+)\)$/ \/\/ (\1)/g'
fi

cp docs/src/modules/ROOT/pages/llms.txt target/site/

mkdir -p target/docs-md
rsync -av --prune-empty-dirs \
  --include="*/" \
  --include="reference/views/**" \
  --include="reference/config/**" \
  --include="reference/jwts.html.md" \
  --exclude="reference/**" \
  --include="*.html.md" \
  --exclude="*" \
  target/site/ target/docs-md/
mkdir -p target/docs-md/ui
cp target/site/_attachments/default-akka-style.css target/docs-md/ui/
(cd target/docs-md && zip -r ../../target/site/sdk/_attachments/akka-docs-md.zip .)

# update ask-akka-agent
#find target/site -name "index.html.md" -prune -o -type f -name "*.html.md" -exec cp {} samples/ask-akka-agent/src/main/resources/md-docs/ \;
