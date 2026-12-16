FROM eclipse-temurin:26-jdk-resolute@sha256:f42e54e2560dea931cbe805510687fae97e64938e1751bd4bff6eeb8ae6c4944

COPY project/build.properties /tmp/build.properties
RUN set -eu; \
    apt-get update -qq; \
    apt-get install -y --no-install-recommends curl; \
    rm -rf /var/lib/apt/lists; \
    version="$(sed -n 's/^sbt.version=//p' /tmp/build.properties)"; \
    curl -fsSL "https://github.com/sbt/sbt/releases/download/v${version}/sbt-${version}.tgz" -o /tmp/sbt.tgz; \
    tar -xzf /tmp/sbt.tgz -C /opt; \
    ln -s /opt/sbt/bin/sbt /usr/local/bin/sbt; \
    rm /tmp/build.properties /tmp/sbt.tgz
