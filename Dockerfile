# Pinned to the fixed 21 release: Java4Shell (CVE-2026-114938, disclosed 2026-11-17) is an
# out-of-bounds write in the HotSpot Base64 decoder, fixed in 21.0.13.1+2. A floating 21 tag
# would resolve to whatever the registry serves at build time; this pin makes the runtime
# auditable and forces a deliberate bump for the next CPU.
FROM eclipse-temurin:21.0.13.1_2-jdk-alpine-3.23 AS build
WORKDIR /app

# Fetch Maven here instead of through ./mvnw. The wrapper's download produced a file that
# failed its own SHA-256 check inside this image, so every image build broke. Doing it
# explicitly keeps .mvn/wrapper/maven-wrapper.properties as the single source of truth and
# fails loudly if the artifact ever stops matching the pin.
# Alpine 3.23 is pinned because the 21.0.13.1+2 Debian tags publish only amd64; the
# release workflow builds amd64 and arm64 from this same Dockerfile.
RUN apk add --no-cache curl unzip ca-certificates

COPY .mvn/wrapper/maven-wrapper.properties /tmp/maven-wrapper.properties
RUN set -eux; \
    URL="$(sed -n 's/^distributionUrl=//p' /tmp/maven-wrapper.properties | tr -d '[:space:]')"; \
    SUM="$(sed -n 's/^distributionSha256Sum=//p' /tmp/maven-wrapper.properties | tr -d '[:space:]')"; \
    test -n "$URL"; \
    test -n "$SUM"; \
    curl -fsSL --retry 3 -o /tmp/maven.zip "$URL"; \
    echo "$SUM  /tmp/maven.zip" | sha256sum -c -; \
    unzip -q /tmp/maven.zip -d /opt; \
    ln -sfn "$(echo /opt/apache-maven-*/bin/mvn)" /usr/local/bin/mvn; \
    rm -f /tmp/maven.zip /tmp/maven-wrapper.properties; \
    mvn -v

COPY pom.xml ./
COPY path-gateway/pom.xml path-gateway/pom.xml
COPY path-spring-ai/pom.xml path-spring-ai/pom.xml
RUN mvn -B -q -DskipTests dependency:go-offline

COPY path-gateway/src/ path-gateway/src/
# The gateway does not depend on the adapter, so the image build skips the Spring AI module.
RUN mvn -B -q -DskipTests -pl path-gateway package

FROM eclipse-temurin:21.0.13.1_2-jre-alpine-3.23
WORKDIR /app

# curl is here for the container health check below: Dokploy (and Docker) can act on it,
# and it is one small, patched package rather than the whole JDK toolchain.
RUN apk add --no-cache curl

# Optional Infisical injection: the CLI is baked in (pinned version + per-arch
# SHA-256, verified at build time like the Maven fetch above) so the entrypoint
# can run the gateway through `infisical run` when machine-identity credentials
# are present in the environment. Without them the gateway boots plain java.
ARG INFISICAL_VERSION=0.45.20
ARG INFISICAL_SHA256_AMD64=ab73be1bbb9b7c5e38711f2d1bbea017dc8d3cf1205c8c3ac74a61d542b3b65a
ARG INFISICAL_SHA256_ARM64=9264109bc23ae054819a7b8cbf6a9ed7261d1c63687c53f763979b5aca401a85
RUN set -eu; \
    case "$(uname -m)" in \
      x86_64|amd64) arch=amd64; sum="$INFISICAL_SHA256_AMD64" ;; \
      aarch64|arm64) arch=arm64; sum="$INFISICAL_SHA256_ARM64" ;; \
      *) echo "unsupported arch $(uname -m) for Infisical CLI" >&2; exit 1 ;; \
    esac; \
    curl -fsSL --retry 3 -o /tmp/infisical.tar.gz \
      "https://github.com/Infisical/cli/releases/download/v${INFISICAL_VERSION}/cli_${INFISICAL_VERSION}_linux_${arch}.tar.gz"; \
    echo "${sum}  /tmp/infisical.tar.gz" | sha256sum -c -; \
    mkdir -p /opt/infisical; \
    tar -xzf /tmp/infisical.tar.gz -C /opt/infisical; \
    bin="$(find /opt/infisical -name infisical -type f | head -n 1)"; \
    test -n "$bin"; \
    install -m 0755 "$bin" /usr/local/bin/infisical; \
    rm -rf /tmp/infisical.tar.gz /opt/infisical; \
    infisical --version

COPY --from=build /app/path-gateway/target/path-*.jar app.jar
COPY docker-entrypoint.sh /app/docker-entrypoint.sh

# Run as an unprivileged user (Trivy DS-0002) and keep ./data writable for the H2 file
# and the generated master key.
RUN addgroup -S -g 1001 path \
    && adduser -S -D -u 1001 -G path -h /app -s /sbin/nologin path \
    && chown -R path:path /app
USER path

ENV PORT=8080
EXPOSE 8080

# Readiness includes drain state: a shutting-down pod reports 503, which is what a rolling
# update should see. Uses the same endpoint the Helm chart probes.
HEALTHCHECK --interval=30s --timeout=3s --start-period=40s --retries=3 \
  CMD curl -fsS http://127.0.0.1:8080/actuator/health || exit 1

ENTRYPOINT ["/bin/sh", "/app/docker-entrypoint.sh"]
