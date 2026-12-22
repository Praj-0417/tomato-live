#!/usr/bin/env bash
# One-time setup of a fresh Ubuntu 24.04 VM. Safe to run again.
# Usage, as the admin user (not root): bash server-setup.sh
set -euo pipefail
[ "$(id -u)" -ne 0 ] || { echo "run as the admin user, not root"; exit 1; }
export DEBIAN_FRONTEND=noninteractive
step() { printf '\n== %s\n' "$1"; }

step "System updates"
sudo apt-get update -q
sudo -E apt-get upgrade -yq
sudo -E apt-get install -yq ca-certificates curl ufw fail2ban unattended-upgrades
printf 'APT::Periodic::Update-Package-Lists "1";\nAPT::Periodic::Unattended-Upgrade "1";\n' \
  | sudo tee /etc/apt/apt.conf.d/20auto-upgrades >/dev/null

step "Docker from Docker's own repository"
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc
. /etc/os-release
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $VERSION_CODENAME stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list >/dev/null
sudo apt-get update -q
sudo -E apt-get install -yq docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
sudo systemctl enable --now docker
sudo usermod -aG docker "$USER"

step "2 GB swap"
if [ ! -f /swapfile ]; then
  sudo fallocate -l 2G /swapfile
  sudo chmod 600 /swapfile
  sudo mkswap /swapfile
fi
swapon --show=NAME --noheadings | grep -x /swapfile >/dev/null || sudo swapon /swapfile
grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab >/dev/null

step "Firewall and fail2ban"
sudo ufw allow OpenSSH
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw --force enable
printf '[sshd]\nenabled = true\nbackend = systemd\n' | sudo tee /etc/fail2ban/jail.d/sshd.local >/dev/null
sudo systemctl enable fail2ban
sudo systemctl restart fail2ban

step "App directory and nightly backup (21:30 UTC = 03:00 IST)"
sudo mkdir -p /opt/tomato/backups
sudo chown -R "$USER:$USER" /opt/tomato
line='30 21 * * * /opt/tomato/deploy/backup.sh >> /opt/tomato/backups/backup.log 2>&1'
{ crontab -l 2>/dev/null | grep -vF /opt/tomato/deploy/backup.sh || true; echo "$line"; } | crontab -

step "Deploy key for GitHub Actions"
mkdir -p ~/.ssh && chmod 700 ~/.ssh
[ -f ~/.ssh/tomato_deploy ] || ssh-keygen -q -t ed25519 -N "" -C tomato-deploy -f ~/.ssh/tomato_deploy
touch ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys
grep -qxF "$(cat ~/.ssh/tomato_deploy.pub)" ~/.ssh/authorized_keys || cat ~/.ssh/tomato_deploy.pub >> ~/.ssh/authorized_keys

step "Result"
docker --version
docker compose version
swapon --show
sudo ufw status
sudo fail2ban-client status sshd
echo "SSH_USER is $USER. The private key for the SSH_KEY secret is ~/.ssh/tomato_deploy:"
echo "copy it straight into GitHub, then delete it here. Log out and in for the docker group."
