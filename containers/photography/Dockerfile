FROM eclipse-temurin:27-jdk-resolute@sha256:3240edc68020ae7017f807988f1cae752b5d083879a351c1f28dc6b270a084a2 AS jre

COPY --chown=1000:1000 app/lib/ /app/lib/
RUN set -eu; \
    classpath="$(find /app/lib -name '*.jar' -print | paste -sd: -)"; \
    if ! jdeps --print-module-deps --ignore-missing-deps --multi-release base \
      --class-path "$classpath" /app/lib/*photography-backend-*.jar \
      > /tmp/jdeps-modules 2> /tmp/jdeps-errors; then \
      cat /tmp/jdeps-errors /tmp/jdeps-modules; \
      exit 1; \
    fi; \
    printf 'jdeps modules: '; cat /tmp/jdeps-modules; \
    java --list-modules | cut -d@ -f1 > /tmp/jdk-modules; \
    printf '%s\n' java.desktop java.sql jdk.crypto.ec jdk.unsupported > /tmp/required-modules; \
    tr ',' '\n' < /tmp/jdeps-modules | grep -Fxf /tmp/jdk-modules >> /tmp/required-modules; \
    modules="$(sort -u /tmp/required-modules | paste -sd, -)"; \
    printf 'jlink modules: %s\n' "$modules"; \
    jlink -J-XX:ActiveProcessorCount=2 --add-modules "$modules" --strip-debug --no-man-pages --no-header-files \
      --compress=zip-6 --generate-cds-archive --output /jre; \
    mkdir -p /mounts/data /mounts/thumbnails /mounts/photos

FROM gcr.io/distroless/java-base-debian13:nonroot@sha256:9fee44b53353491f3e2cf4ff8197132f9232ecc41f450026d6f1556ca66434e4

WORKDIR /app
COPY --from=jre /jre /opt/java
COPY --from=jre --chown=1000:1000 /mounts/ /
COPY --chown=1000:1000 app/lib/ /app/lib/

ENV PHOTOGRAPHY_HOST=0.0.0.0
USER 1000:1000
EXPOSE 8080
ENTRYPOINT ["/opt/java/bin/java", "-Xmx2g", "-Djava.awt.headless=true", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow", "-cp", "/app/lib/*", "photography.app.runtime.Main"]
