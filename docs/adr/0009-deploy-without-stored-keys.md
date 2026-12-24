# ADR 0009: Deploy through Azure sign-in, without stored keys

Status: accepted

## Context
The first deploy job copied the image over SSH. That needed a private key in GitHub secrets and
port 22 open to every address, because GitHub's runners have no fixed IPs. A leaked key would
have given a shell on the VM from anywhere.

## Decision
- **OIDC sign-in:** Azure trusts GitHub's token for this repository's `main` branch only
  (federated credential). Each run gets a token that expires within the hour. Nothing is stored.
- **Least privilege:** the identity has a custom role with two actions, read and run-command, on
  this one VM.
- **Image through GHCR:** the runner pushes the image, and the VM pulls it with the job's own
  token, which stops working when the job ends.
- **`az vm run-command` instead of SSH:** port 22 stays closed. Admin access uses the same route
  from Azure Cloud Shell.

## Consequences
- Run-command runs as root, so anyone who can push to `main` can control the VM. That was already
  true with SSH, since the deploy user was in the docker group.
- Run-command reports success even when the script fails and returns only the end of its output,
  so the workflow checks for the script's `DEPLOY_OK` line.
- Azure keeps a copy of each script on the VM, readable by root only. It holds the expired GHCR token.
- **Rollback:** if a new version is not healthy within 2 minutes, `remote-deploy.sh` restores the
  previous image, compose file and Caddyfile, and the run fails with "rolled back to ...". A
  database migration is not undone, so migrations must stay compatible with the version before.
- **Freeze:** setting the repository variable `AUTO_DEPLOY` to `off` stops pushes from deploying.
  "Run workflow" still does.
- Each deploy recreates the app container, so the API is down while the new one starts (about 15 s).
