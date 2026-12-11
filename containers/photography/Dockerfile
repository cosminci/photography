FROM eclipse-temurin:26.0.2.1_1-jre-noble@sha256:adfd44c114916dc79fa9a24087fbac34252096edb9892d1c2d9d82db3f8947b3

COPY --chown=1000:1000 app/lib/ /app/lib/
RUN mkdir -p /data /thumbnails /photos && chown 1000:1000 /data /thumbnails

WORKDIR /app
ENV PHOTOGRAPHY_HOST=0.0.0.0
USER 1000:1000
EXPOSE 8080
ENTRYPOINT ["java", "-Xmx2g", "-Djava.awt.headless=true", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow", "-cp", "/app/lib/*", "photography.app.runtime.Main"]
