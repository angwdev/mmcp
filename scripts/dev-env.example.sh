# Copy to scripts/dev-env.local.sh (git-ignored) and fill in your hosts. Sourced by scripts/dev-env.sh.
DEV_HOST="my-dev-host"                  # ssh host that runs the dev containers (and can reach the live volume)
DEV_TS_IP="100.64.0.1"                  # address the dev container's ports are published on
DEV_ROOT="/home/ubuntu/mmcp-dev"        # holds full/ and min/ server folders
# LIVE_VOLUME="/var/lib/pterodactyl/volumes/<server-uuid>"   # live server folder, for live-deploy.sh / dev-seed.sh
