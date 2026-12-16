FROM eclipse-temurin:26-jre-resolute@sha256:49c4e52327ba17a83ca5aeb288583805958784a724bce03d97e1092c636221c7

COPY --chown=1000:1000 app/lib/ /app/lib/
RUN mkdir -p /data /thumbnails /photos && chown 1000:1000 /data /thumbnails

WORKDIR /app
ENV PHOTOGRAPHY_HOST=0.0.0.0
USER 1000:1000
EXPOSE 8080
ENTRYPOINT ["java", "-Xmx2g", "-Djava.awt.headless=true", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow", "-cp", "/app/lib/*", "photography.app.runtime.Main"]
