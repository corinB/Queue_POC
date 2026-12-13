FROM eclipse-temurin:21.0.10_7-jre-alpine AS java
FROM nginx:1.28-alpine

ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="${JAVA_HOME}/bin:${PATH}"
COPY --from=java /opt/java/openjdk/ /opt/java/openjdk/
COPY start-colocated.sh /usr/local/bin/start-colocated
RUN apk add --no-cache libgcc libstdc++ zlib \
    && sed -i 's/\r$//' /usr/local/bin/start-colocated \
    && chmod +x /usr/local/bin/start-colocated \
    && java -version \
    && sh -n /usr/local/bin/start-colocated

ENTRYPOINT ["/usr/local/bin/start-colocated"]
