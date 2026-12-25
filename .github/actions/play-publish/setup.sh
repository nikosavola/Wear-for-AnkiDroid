#!/usr/bin/env bash
# Lets GitHub Actions in the named repositories publish to Google Play without a stored key.
# Run it in Google Cloud Shell, or anywhere gcloud is signed in. Running it again is safe, and
# adds further repositories:
#
#   setup.sh <google-cloud-project-id> <owner/repo>...
set -euo pipefail

if [[ $# -lt 2 ]]; then
  echo "usage: $0 <google-cloud-project-id> <owner/repo>..." >&2
  exit 2
fi
project="$1"
shift
owner="${1%%/*}"
for repo in "$@"; do
  if [[ "$repo" != "$owner"/?* ]]; then
    echo "$repo does not belong to $owner, and one setup serves one owner" >&2
    exit 2
  fi
done

pool=github
provider=github-releases
account="play-publisher@$project.iam.gserviceaccount.com"

# The number stays with the account, while a freed name could be registered by someone else.
owner_id="$(curl -fsS "https://api.github.com/users/$owner" | sed -n 's/^  "id": \([0-9]*\),*$/\1/p')"
[[ "$owner_id" =~ ^[0-9]+$ ]] || { echo "could not look up $owner on GitHub" >&2; exit 1; }

gcloud services enable androidpublisher.googleapis.com iamcredentials.googleapis.com \
  sts.googleapis.com --project="$project"

gcloud iam service-accounts describe "$account" --project="$project" >/dev/null 2>&1 ||
  gcloud iam service-accounts create play-publisher --project="$project" \
    --display-name="Google Play releases from GitHub"

gcloud iam workload-identity-pools describe "$pool" --project="$project" \
  --location=global >/dev/null 2>&1 ||
  gcloud iam workload-identity-pools create "$pool" --project="$project" \
    --location=global --display-name="GitHub Actions"

# Only the main branch and release tags may sign in.
gcloud iam workload-identity-pools providers describe "$provider" --project="$project" \
  --location=global --workload-identity-pool="$pool" >/dev/null 2>&1 ||
  gcloud iam workload-identity-pools providers create-oidc "$provider" --project="$project" \
    --location=global --workload-identity-pool="$pool" \
    --issuer-uri="https://token.actions.githubusercontent.com" \
    --attribute-mapping="google.subject=assertion.sub,attribute.repository=assertion.repository" \
    --attribute-condition="assertion.repository_owner_id == '$owner_id' && (assertion.ref == 'refs/heads/main' || assertion.ref.startsWith('refs/tags/v'))"

number="$(gcloud projects describe "$project" --format='value(projectNumber)')"
pool_name="projects/$number/locations/global/workloadIdentityPools/$pool"
for repo in "$@"; do
  gcloud iam service-accounts add-iam-policy-binding "$account" --project="$project" \
    --role=roles/iam.workloadIdentityUser --condition=None --format=none \
    --member="principalSet://iam.googleapis.com/$pool_name/attribute.repository/$repo"
done

echo
echo "Now invite $account in Play Console under Users and permissions, and give it"
echo "these permissions for the app: 'Release apps to testing tracks' and"
echo "'Release to production, exclude devices, and use Play App Signing'."
echo
echo "Then set the repository variables:"
for repo in "$@"; do
  echo "  gh variable set PLAY_SERVICE_ACCOUNT -R $repo -b '$account'"
  echo "  gh variable set PLAY_IDENTITY_PROVIDER -R $repo -b '$pool_name/providers/$provider'"
done
