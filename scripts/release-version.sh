#!/bin/bash -e
#
# Validates and orders SDK release versions: X.Y.Z, or X.Y.0-(alpha|beta|rc)NN for prereleases.
#
# Usage:
#   release-version.sh validate <version>   exits 1 unless the version is a valid release version
#   release-version.sh base <version>       prints X.Y.0, the version in the release branch name
#   release-version.sh compare <a> <b>      prints -1, 0 or 1 as a is below, equal to or above b

stable_re='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'
prerelease_re='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.0-(alpha|beta|rc)(0[1-9]|[1-9][0-9])$'

usage() {
  echo "Usage: $0 validate|base <version>, or $0 compare <a> <b>" >&2
  exit 2
}

require_valid() {
  if [[ ! "$1" =~ $stable_re && ! "$1" =~ $prerelease_re ]]; then
    echo "Invalid version '$1': expected X.Y.Z or X.Y.0-(alpha|beta|rc)NN" >&2
    exit 1
  fi
}

# Prints "major minor patch stage counter", where stage is 0-2 for alpha/beta/rc and 3 for stable.
sort_key() {
  if [[ "$1" =~ $stable_re ]]; then
    echo "${BASH_REMATCH[1]} ${BASH_REMATCH[2]} ${BASH_REMATCH[3]} 3 0"
  elif [[ "$1" =~ $prerelease_re ]]; then
    local stage
    case "${BASH_REMATCH[3]}" in
      alpha) stage=0 ;;
      beta) stage=1 ;;
      rc) stage=2 ;;
    esac
    echo "${BASH_REMATCH[1]} ${BASH_REMATCH[2]} 0 $stage $((10#${BASH_REMATCH[4]}))"
  fi
}

case "$1" in
  validate)
    [[ $# -eq 2 ]] || usage
    require_valid "$2"
    ;;
  base)
    [[ $# -eq 2 ]] || usage
    require_valid "$2"
    [[ "$2" =~ ^([0-9]+)\.([0-9]+)\. ]]
    echo "${BASH_REMATCH[1]}.${BASH_REMATCH[2]}.0"
    ;;
  compare)
    [[ $# -eq 3 ]] || usage
    require_valid "$2"
    require_valid "$3"
    read -r -a a <<< "$(sort_key "$2")"
    read -r -a b <<< "$(sort_key "$3")"
    for i in 0 1 2 3 4; do
      if (( a[i] < b[i] )); then echo -1; exit 0; fi
      if (( a[i] > b[i] )); then echo 1; exit 0; fi
    done
    echo 0
    ;;
  *) usage ;;
esac
