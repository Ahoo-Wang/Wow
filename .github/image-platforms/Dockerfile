# The proof that the binfmt and BuildKit images image-deploy.yml's push job names build both platforms the release
# pushes (#8474): ci.yml's image-platforms job builds this, with no push, through the same two pinned references. A RUN
# on each platform is real work: on the amd64 runner the arm64 one executes only through the QEMU emulator binfmt
# installed, and it fails unless the kernel reports the architecture BuildKit built it for.
FROM busybox:1.38.0@sha256:850f8d5ddea5167d5818f023fbbf809d9dcffc9d3c844e597e26b27b401ab7d5
ARG TARGETARCH
RUN case "$TARGETARCH" in amd64) want=x86_64 ;; arm64) want=aarch64 ;; *) want=unknown ;; esac; \
    machine=$(uname -m); \
    echo "$TARGETARCH runs as $machine"; \
    [ "$machine" = "$want" ]
