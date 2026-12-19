FROM eclipse-temurin:26-jdk-noble@sha256:9c0e8eddecccc0d5679b317b0c90fa7103ad25cae33df1c00280675eb681c7f8

COPY project/build.properties /tmp/build.properties
# jar, not tar: Ubuntu's tar fails under amd64 emulation on arm64 hosts.
RUN set -eu; \
    sed -i 's|http://archive.ubuntu.com/ubuntu|https://archive.ubuntu.com/ubuntu|g' /etc/apt/sources.list.d/ubuntu.sources; \
    apt-get update -qq; \
    apt-get install -y --no-install-recommends curl; \
    rm -rf /var/lib/apt/lists; \
    version="$(sed -n 's/^sbt.version=//p' /tmp/build.properties)"; \
    curl -fsSL "https://github.com/sbt/sbt/releases/download/v${version}/sbt-${version}.zip" -o /tmp/sbt.zip; \
    cd /opt; \
    jar xf /tmp/sbt.zip; \
    chmod +x sbt/bin/sbt; \
    curl -fsSL "https://repo1.maven.org/maven2/org/slf4j/slf4j-nop/1.7.36/slf4j-nop-1.7.36.jar" -o sbt/slf4j-nop.jar; \
    echo "c214958b07816cb4412b30c7bdbd4308ffdc6ba2a83767b8f3a9229cbd9274d6  sbt/slf4j-nop.jar" | sha256sum -c -; \
    rm /tmp/build.properties /tmp/sbt.zip

ENV SBT_OPTS=-Dsbt.extraClasspath=/opt/sbt/slf4j-nop.jar
ENV PATH=/opt/sbt/bin:$PATH
