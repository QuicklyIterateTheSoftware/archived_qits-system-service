# qits-platform-system as a GraalVM-native container IMAGE — the same shape as every other qits
# service's docker/Dockerfile: a Mandrel builder stage compiles the binary, a minimal runtime stage
# carries only it plus the two programs this service actually forks.
#
# This file is not how the binary is built; it is how the binary is SHIPPED. `.sdkmanrc` names
# 25.0.2-graalce, so `sdk env && ./mvnw package -Dnative` produces service/target/qits-platform-system
# locally with no container involved. What this adds is the image around it — and a way for a machine
# with no GraalVM to get a binary at all, since the builder stage brings its own native-image.
#
# Build from the repo root:
#
#     docker build -t qits/qits-platform-system:latest -f docker/Dockerfile .
#
# --- READ THIS BEFORE DEPLOYING: the socket is not in this image ----------------------------------
# This service does its work by shelling out to the docker CLI, so the runtime stage below is
# deliberately NOT "the binary and nothing else". TWO external programs are part of this service's
# runtime and no config value substitutes for either; both are installed below. But the CLI is only
# half of what a deployment supplies, and the other half is a decision rather than a default:
#
#   THE DOCKER SOCKET IS NOT IN THIS IMAGE. Run with
#   `-v /var/run/docker.sock:/var/run/docker.sock --group-add <the socket's gid>`, or every read
#   this service exists to serve answers 503 and no terminal starts.
#
# That mount hands this container control of the host's docker daemon, which is root-equivalent, so
# it is left as an explicit deployment act rather than baked in. `--group-add` is the other half of
# the same act: this image runs as UID 1001 in group 0, and the socket is `root:docker` 0660, so
# without the daemon's group the CLI is present and every call is a permission denial. This is the
# platform's THIRD socket holder, after qits-containers and qits-deployments; the grant is written
# down in cli-bootstrap's extras block for this app, which is where a reader should find it.
#
# `docker run` with no socket therefore starts, serves the client and answers 503 on every read.
# That is the honest behaviour: an unreachable daemon is a runtime condition this service reports,
# not a packaging error, and there is nothing an ENV here could point at that would be right.
#
# The platform's public domain; release recipes pass `--opt build-arg:QITS_DOMAIN`. Global so the
# FROM lines below can read it.
ARG QITS_DOMAIN=wohlben.eu
ARG QITS_MAVEN_REPOSITORY_URL
ARG QITS_MAVEN_CENTRAL_URL

# --- stage `build`: native-compile ----------------------------------------------------------------
# The builder JDK MUST be 25: native-image cannot read bytecode newer than its own JDK, and this
# project targets release 25.
#
# `mirror.qits.${QITS_DOMAIN}/quay/…` is qits-mirror's pull-through mirror of quay.io: the
# first build fetches the image from upstream and caches it, every later build is served from local
# disk. The tag is upstream's, unchanged — the mirror revalidates it, so `jdk-25` still moves when
# quay moves it.
FROM mirror.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
USER root
WORKDIR /src

# Fetch the Maven distribution first, keyed only on the wrapper files, so a source-only change does
# not re-download it.
COPY mvnw .
COPY .mvn/ .mvn/
RUN ./mvnw --version

# The whole reactor, not a module list. `-am` builds service's dependency from source —
# `qits-platform-system-domain` is a version this repo never publishes, so a builder container with
# an empty ~/.m2 has nowhere else to get it. Copying module by module would mean editing this file
# every time one is added, and forgetting to would fail the build with an unresolved dependency
# rather than anything that names the real cause. `.dockerignore` is what keeps this cheap.
COPY . .

# --- where the two qits jars come from ------------------------------------------------------------
# This repo depends on qits-auth-core (the forward-auth mechanism and the machine gate) and
# qits-arch-rules, which live only on the platform's own Maven repository. Both platform hosts are
# code plus one input, the public domain:
#
#   https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven   hosted Maven (qits-artifacts)
#   https://mirror.qits.$QITS_DOMAIN/mirror/maven/central      Maven Central cache (qits-mirror)
#
# The RUN below derives both and exports them for that RUN alone; `.qits-maven-settings.xml` reads
# them as ${env.…}, mirroring the `qits-maven` repository id onto the first and Central onto the
# second — an exact id match, which is what gets past Maven's external:http:* blocker without
# permitting arbitrary HTTP repositories. The CI recipe passes QITS_DOMAIN; the default is the live
# platform's, so a plain host-side `docker build` still works.
ARG QITS_DOMAIN=wohlben.eu
ARG QITS_MAVEN_REPOSITORY_URL
ARG QITS_MAVEN_CENTRAL_URL

# --- and how Maven authenticates, once that repository stops answering anonymously -----------------
# The two secret mounts put the CI run's commissioned client into THIS `RUN`'s environment and
# nowhere else — not a layer, not the image history. That is why they are not build args: this image
# is pullable, and a build arg is recorded where anyone who pulls it can read it.
# `.qits-maven-settings.xml` presents them as the username and password of both mirrors.
# The `RUN` reads the two mounted files itself: docker 26's BuildKit has no `env=` mount option.
# FILE form (`/run/secrets/<id>`, read into the command's own environment), not the `env=` mount
# form: env= needs a dockerfile frontend the builder chooses, while the bare file mount is served
# identically by every frontend version — and under the platform builder the frontend is the
# builder's, not this file's, to pick. Absent secrets leave both variables empty (`|| true` is every
# hand build's state), which the settings read exactly as they read unset.
#
# -Dnative flips quarkus.native.enabled (service/pom.xml carries its own `native` profile). Cap
# native-image RAM so the build is deterministic on small machines.
#
# -DskipTests skips execution, not compilation: test sources still compile here. Running them is
# what is not possible in this stage — the PTY suites need a real /dev/pts and the API suites shell
# a fake docker script. `./mvnw verify` on a clone is the gate for those.
#
# --- no Maven cache mount (qits-3027) ------------------------------------------------------------
# Maven resolves through the URLs the runner passes as build args: the node mirror (qits-3004),
# read-only over HTTP. There is no shared cache mount, so no build can write what another reads.
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    export QITS_MAVEN_AUTH_USR="$(cat /run/secrets/qits-client-id 2>/dev/null || true)"; \
    export QITS_MAVEN_AUTH_PSW="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)"; \
    export QITS_MAVEN_REPOSITORY_URL="${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven}"; \
    export QITS_MAVEN_CENTRAL_URL="${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$QITS_DOMAIN/mirror/maven/central}"; \
    for url in "$QITS_MAVEN_REPOSITORY_URL" "$QITS_MAVEN_CENTRAL_URL"; do \
      host=; \
      case "$url" in https://*) host=${url#https://}; host=${host%%/*}; host=${host%:[0-9]*} ;; esac; \
      case "$host" in \
        *[!A-Za-z0-9.-]* | "") QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
        *.qits."$QITS_DOMAIN") ;; \
        *) QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
      esac; \
    done; \
    ./mvnw -B -ntp -s .qits-maven-settings.xml -pl service -am package -Dnative -DskipTests \
      -Dqits.maven.repository.url="$QITS_MAVEN_REPOSITORY_URL" \
      -Dquarkus.native.native-image-xmx=4g \
      org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeBom \
      -DoutputFormat=json -DoutputName=sbom -DschemaVersion=1.6 \
      -Dcyclonedx.skipNotDeployed=false
# makeBom RIDES ON THE INVOCATION ABOVE rather than getting a second one, for the same reason
# everything else in this RUN is one instruction: a second `./mvnw` would be a second layer over a
# native compile, and a re-resolve of the same reactor to produce a document the first run already
# had the model for.
#
# cyclonedx.skipNotDeployed=false is LOAD-BEARING, measured in qits-artifacts-service on its first
# release: `service` is <packaging>quarkus</packaging> and ships as this image rather than as a jar,
# so it skips maven-deploy — and the plugin SKIPS deploy-skipping modules by default, with a green
# build and one INFO line. The sbom stage's COPY then fails on a file nothing wrote. The spelling
# matters too: a bare -DskipNotDeployed=false is silently ignored, and only the cyclonedx.-prefixed
# property reaches the plugin.

# --- sbom -----------------------------------------------------------------------------------------
# The service module's CycloneDX document, exported so the release step can PUT it to the platform's
# SBOM store. A stage rather than a layer of the runtime image, and BEFORE the runtime stage on
# purpose: the last stage is what a plain `docker build` builds, and that must stay the image.
# `.config/qits/ci-event-release.yml` reaches this one with `--opt target=sbom --output type=local`
# using the SAME args and secrets as the image build, so every layer above is a cache hit and the
# export costs seconds rather than a second native compile.
FROM scratch AS sbom
COPY --from=build /src/service/target/sbom.json /sbom.json

# --- runtime --------------------------------------------------------------------------------------
# `mirror.qits.${QITS_DOMAIN}/redhat/…` is the same mirror, pointed at registry.access.redhat.com.
FROM mirror.qits.${QITS_DOMAIN}/redhat/ubi9/ubi-minimal:9.6
WORKDIR /work

# TWO PACKAGES, AND BOTH ARE LOAD-BEARING AT RUNTIME.
#
# `docker-ce-cli` is how this service reads anything at all: every host, swarm and node answer is a
# `docker … --format '{{json .}}'` child, and both terminals are a `docker run -it` / `docker exec
# -it` child on a pseudo-terminal. It comes from Docker's own repository because no UBI repository
# carries a docker-compatible client, and the repo definition is removed again afterwards so the
# shipped image does not carry a third-party package source it has no reason to consult. The
# identical block is in qits-containers', qits-ci's and qits-deployments' Dockerfiles — the other
# services that shell docker — and they should keep matching.
#
# NO `docker-buildx-plugin` and no compose plugin: this service builds no image and runs no stack.
# The vocabulary is reads plus `run`, `exec` and `rm -f` of its own labelled terminal containers.
#
# `util-linux-core` is for `setsid --ctty`, and without it there is no terminal at all. The child
# that runs on the PTY is launched as `sh -c 'exec 0<>"$0" …' <slave> setsid --ctty docker exec …`
# so that the CHILD claims the terminal for its own new session — the PID-1 SIGHUP incident fix
# qits-projects paid for and this service inherited (see terminal/TerminalProcesses). Without
# setsid the docker CLI runs with no controlling terminal: `-t` allocates one on the far side but
# SIGWINCH never reaches the CLI, so a browser resize stops resizing the remote tty.
# --nodocs and no weak deps because an image is not a workstation.
RUN printf '[docker-ce-stable]\nname=Docker CE Stable\nbaseurl=https://download.docker.com/linux/centos/9/$basearch/stable\nenabled=1\ngpgcheck=1\ngpgkey=https://download.docker.com/linux/centos/gpg\n' \
      > /etc/yum.repos.d/docker-ce.repo \
 && microdnf -y --setopt=install_weak_deps=0 --nodocs install docker-ce-cli util-linux-core \
 && microdnf -y clean all \
 && rm -f /etc/yum.repos.d/docker-ce.repo

# curl, so the container answers a docker healthcheck — the deployer injects one at `docker run` and
# polls it through `docker inspect`, and the probe runs INSIDE the container. UBI minimal already
# supplies curl-minimal; assert it is present without installing the conflicting full curl package.
RUN curl --version >/dev/null

# `quarkus.package.output-name` names the binary `qits-platform-system` (no -runner suffix), so the
# process is identifiable in `ps`/`docker top` — which matters more here than elsewhere, because
# this service's own work is spawning `docker` children and its process tree gets read while
# debugging a host. That name is spelled a third time in service/pom.xml as failsafe's
# `native.image.path`; all three move together.
COPY --from=build --chown=1001:root /src/service/target/qits-platform-system /work/qits-platform-system
RUN chmod +x /work/qits-platform-system

# THE MOUNT POINT FOR THE CLI's OWN CONFIG, created here so it is OWNED. The deployment mounts a
# volume at /work/config and sets DOCKER_CONFIG to it, because uid 1001 has no HOME: without one the
# CLI writes its warning about an unwritable config onto the user's terminal, in the middle of
# glances. The volume also carries the registry + mirror credential the glances pull needs — the
# edge grants no anonymous reads. Docker seeds a fresh named volume from whatever the image has at
# the mount path, ownership included; with no such directory it makes one root-owned 0755 and the
# CLI cannot write there at all. Group-writable and group-root because a ubi image is meant to
# survive being assigned an arbitrary uid with gid 0.
RUN mkdir -p /work/config && chown 1001:root /work/config && chmod 775 /work/config

# NO MOUNT POINT FOR DATA. This service stores nothing: every answer is read live and every terminal
# dies with the process.

# 8080: plain HTTP, where the edge proxies and the deployer probes health. 443: TLS with the
# platform certificate, once the deployer hands it over (tls: wildcard, qits-3260). uid 1001 may
# bind 443: Docker sets net.ipv4.ip_unprivileged_port_start=0 in the container.
EXPOSE 8080 443
USER 1001

# Everything this service serves hangs off /system — the API and the terminal socket at
# /system/api/* and health, openapi and swagger-ui at /system/q/* — because qits-gateway
# routes verbatim by prefix. The paths are in application.properties, not here; see README.md.
ENTRYPOINT ["/work/qits-platform-system", "-Dquarkus.http.host=0.0.0.0"]
