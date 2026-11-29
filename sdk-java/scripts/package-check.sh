#!/bin/sh
# Checks the packaged artifacts in target/ before they are published: the jar is a named module
# with only API packages exported and no test classes, the sources and Javadoc jars exist, and the
# POM inside the jar has the fields Maven Central needs (licence, scm, url, developers).
#
# Runs inside the dev container after `package` (or `verify`):
#   docker compose run --rm dev ./mvnw -o clean verify
#   docker compose run --rm dev sh scripts/package-check.sh
# Prints one line per check (ok / FAIL / skip) and exits non-zero on any failure.
# An optional argument names another build folder (default target). `--signed` (after a signed
# release build, -Prelease without -Dgpg.skip) also requires an ASCII-armored signature (.asc)
# next to every published file: the jars, the POM and the SBOM.
set -u

SIGNED=0
TARGET=target
for arg in "$@"; do
  case "$arg" in
    "--signed") SIGNED=1 ;;
    -*)
      echo "usage: package-check.sh [--signed] [build folder]"
      exit 2
      ;;
    *) TARGET=$arg ;;
  esac
done
MODULE=in.tradesmartonline.sdk
MAIN_CLASS=in.tradesmartonline.sdk.cli.Main
POM_ENTRY=META-INF/maven/in.tradesmartonline/tradesmart/pom.xml
failures=0

ok() { echo "ok:   $*"; }
fail() {
  echo "FAIL: $*"
  failures=$((failures + 1))
}
skip() { echo "skip: $*"; }

work=$(mktemp -d) || exit 2
trap 'rm -rf "$work"' EXIT

# The main jar: tradesmart-<version>.jar, exactly one, without a classifier.
jars=$(ls "$TARGET"/tradesmart-*.jar 2>/dev/null | grep -vE -- '-(sources|javadoc|cyclonedx)\.jar$')
count=$(printf '%s\n' "$jars" | grep -c .)
if [ "$count" -ne 1 ]; then
  echo "FAIL: expected one main jar in $TARGET/, found $count (run clean package)"
  exit 1
fi
jar=$jars
base=${jar%.jar}
ok "main jar $jar"

jar tf "$jar" > "$work/entries" 2>/dev/null || {
  echo "FAIL: $jar is not a readable jar"
  exit 1
}

# module-info.class at the root, and the module's exports.
if grep -qx 'module-info.class' "$work/entries"; then
  ok "module-info.class present"
else
  fail "module-info.class missing from the jar"
fi
if jar --describe-module --file "$jar" > "$work/module" 2>&1; then
  if head -n 1 "$work/module" | grep -qE "^$MODULE(@| |$)"; then
    ok "module name $MODULE"
  else
    fail "module name is not $MODULE: $(head -n 1 "$work/module")"
  fi
  grep '^exports ' "$work/module" | sed 's/^exports //' > "$work/exports"
  if grep -qx "$MODULE" "$work/exports"; then
    ok "exports $MODULE ($(grep -c . "$work/exports") packages)"
  else
    fail "the root package $MODULE is not exported"
  fi
  hidden=$(grep -E '\.(impl|cli)(\.|$)' "$work/exports" | tr '\n' ' ')
  if [ -z "$hidden" ]; then
    ok "no impl or cli package exported"
  else
    fail "impl or cli packages exported: $hidden"
  fi
  # Nor exported to named modules only (`qualified exports P to M`), nor opened for reflection
  # (`opens P`, `qualified opens P to M`, or an `open module`, which opens every package).
  leaked=$(grep -E '^(qualified exports|opens|qualified opens) [^ ]*\.(impl|cli)(\.[^ ]*)?( |$)' \
    "$work/module" | tr '\n' ';')
  if [ -z "$leaked" ]; then
    ok "no impl or cli package in qualified exports or opens"
  else
    fail "impl or cli packages in qualified exports or opens: $leaked"
  fi
  if head -n 1 "$work/module" | grep -qE ' open$'; then
    fail "the module is an open module (every package, impl and cli included, is open)"
  else
    ok "not an open module"
  fi
else
  fail "jar --describe-module failed: $(head -n 1 "$work/module")"
fi

# The login command's entry point.
jar_abs=$(cd "$(dirname "$jar")" && pwd)/$(basename "$jar")
(cd "$work" && jar xf "$jar_abs" META-INF/MANIFEST.MF "$POM_ENTRY" 2>/dev/null)
if tr -d '\r' < "$work/META-INF/MANIFEST.MF" 2>/dev/null | grep -qx "Main-Class: $MAIN_CLASS"; then
  ok "Main-Class $MAIN_CLASS"
else
  fail "the manifest has no Main-Class: $MAIN_CLASS"
fi

# No test classes or test resources: no entry that the test build compiled, and none with a test
# name or in a test-only package.
tests_found=$(grep -E '(Test|Tests|IT)(\$[^/]*)?\.class$|/(conformance|integration|unit|live|liveorders|support)/|^junit-platform\.properties$' "$work/entries")
for classes in "$TARGET/test-classes" "$TARGET"/jdk*/test-classes; do
  [ -d "$classes" ] || continue
  (cd "$classes" && find . -name '*.class' | sed 's|^\./||') > "$work/test-entries"
  overlap=$(grep -Fxf "$work/test-entries" "$work/entries")
  tests_found=$(printf '%s\n%s' "$tests_found" "$overlap")
done
tests_found=$(printf '%s\n' "$tests_found" | grep . | sort -u)
if [ -z "$tests_found" ]; then
  ok "no test classes in the jar"
else
  fail "test classes in the jar: $(printf '%s\n' "$tests_found" | head -n 5 | tr '\n' ' ')"
fi

# The sources and Javadoc jars.
check_jar() { # <file> <kind> <entry it must hold>
  if [ ! -s "$1" ]; then
    fail "$2 jar missing: $1"
  elif jar tf "$1" 2>/dev/null | grep -qx "$3"; then
    ok "$2 jar $1"
  else
    fail "$2 jar $1 has no $3"
  fi
}
check_jar "$base-sources.jar" sources module-info.java
check_jar "$base-javadoc.jar" Javadoc index.html

# The POM published with the jar: project-level url, licence, scm and developer, each non-empty.
pom=$work/$POM_ENTRY
if [ ! -s "$pom" ]; then
  fail "no POM in the jar ($POM_ENTRY)"
else
  # Prints the path of every element with text (comments dropped), e.g. /project/scm/url.
  awk '{ doc = doc $0 "\n" }
    END {
      while ((i = index(doc, "<!--")) > 0) {
        rest = substr(doc, i + 4); j = index(rest, "-->")
        if (j == 0) { doc = substr(doc, 1, i - 1); break }
        doc = substr(doc, 1, i - 1) substr(rest, j + 3)
      }
      path = ""
      while (match(doc, /<[^>]*>/)) {
        text = substr(doc, 1, RSTART - 1); tag = substr(doc, RSTART + 1, RLENGTH - 2)
        doc = substr(doc, RSTART + RLENGTH)
        if (tag ~ /^[?!]/ || tag ~ /\/$/) continue
        if (tag ~ /^\//) {
          if (text ~ /[^ \t\r\n]/) print path
          sub(/\/[^\/]*$/, "", path)
          continue
        }
        name = tag; sub(/[ \t\r\n].*/, "", name); path = path "/" name
      }
    }' "$pom" | sort -u > "$work/pom-paths"
  for field in /project/url /project/licenses/license/name /project/licenses/license/url \
    /project/scm/url /project/scm/connection /project/developers/developer/id \
    /project/developers/developer/name /project/developers/developer/email; do
    if grep -qx "$field" "$work/pom-paths"; then
      ok "POM $field"
    else
      fail "POM has no $field"
    fi
  done
fi

# The CycloneDX SBOM: the online build writes and attaches it; an offline (-o) build skips it.
for sbom in "$TARGET/bom.json" "$TARGET/bom.xml"; do
  if [ -s "$sbom" ]; then
    if grep -q -i 'cyclonedx' "$sbom"; then
      ok "SBOM $sbom"
    else
      fail "SBOM $sbom is not a CycloneDX document"
    fi
  elif [ "$SIGNED" -eq 1 ]; then
    fail "no SBOM $sbom (a release build makes it)"
  else
    skip "no SBOM $sbom (an offline build skips it; the release build requires it)"
  fi
done

# Signatures (--signed): maven-gpg-plugin writes <file>.asc next to each published file of the
# build folder, the POM included (copied to <base>.pom first). Without --signed (a dry run with
# -Dgpg.skip, or a plain verify) they are not checked.
if [ "$SIGNED" -eq 1 ]; then
  for file in "$jar" "$base-sources.jar" "$base-javadoc.jar" "$base.pom" \
    "$TARGET/bom.json" "$TARGET/bom.xml"; do
    if [ ! -s "$file.asc" ]; then
      fail "no signature $file.asc"
    elif head -n 1 "$file.asc" | tr -d '\r' | grep -qx -- '-----BEGIN PGP SIGNATURE-----'; then
      ok "signature $file.asc"
    else
      fail "$file.asc is not an ASCII-armored signature"
    fi
  done
else
  skip "signatures not checked (pass --signed after a signed release build)"
fi

if [ "$failures" -ne 0 ]; then
  echo "package check: $failures failed"
  exit 1
fi
echo "package check: all passed"
