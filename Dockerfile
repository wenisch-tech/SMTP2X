# syntax=docker/dockerfile:1.29
# Chainguard JRE is the runtime image. The small scaffold stage creates the
# writable data directory used by the application.
# CI passes the base image pinned to the digest it resolved, so the base.digest label is exact.
ARG BASE_IMAGE=cgr.dev/chainguard/jre:latest
FROM cgr.dev/chainguard/wolfi-base:latest AS scaffold
RUN mkdir -p /app/data && chmod 0777 /app/data
FROM ${BASE_IMAGE}
WORKDIR /app
ARG BUILD_DATE=unknown
ARG BUILD_VERSION=dev
ARG BUILD_REVISION=unknown
ARG BASE_DIGEST
# https://github.com/opencontainers/image-spec/blob/main/annotations.md
# Keep in step with the metadata list in .github/workflows/ci.yml. Labels are public and
# unverified: no secrets, e-mail addresses or internal names. Origin is proven by the signature.
LABEL org.opencontainers.image.title="SMTP2X" \
      org.opencontainers.image.description="Self-hosted SMTP gateway that turns notification emails into GitLab, GitHub or Forgejo issues, Mattermost messages and webhooks." \
      org.opencontainers.image.url="https://github.com/wenisch-tech/SMTP2X" \
      org.opencontainers.image.documentation="https://github.com/wenisch-tech/SMTP2X#readme" \
      org.opencontainers.image.source="https://github.com/wenisch-tech/SMTP2X" \
      org.opencontainers.image.authors="Jean-Fabian Wenisch (https://wenisch.tech)" \
      org.opencontainers.image.vendor="wenisch.tech" \
      org.opencontainers.image.licenses="AGPL-3.0-only" \
      org.opencontainers.image.version="${BUILD_VERSION}" \
      org.opencontainers.image.revision="${BUILD_REVISION}" \
      org.opencontainers.image.created="${BUILD_DATE}" \
      org.opencontainers.image.base.name="cgr.dev/chainguard/jre:latest" \
      org.opencontainers.image.base.digest="${BASE_DIGEST}" \
      tech.wenisch.image.verify="https://github.com/wenisch-tech/SMTP2X#releases-and-verification"
COPY --from=scaffold /app/data /app/data
COPY target/smtp2x-*.jar /app/app.jar
ENV JAVA_TOOL_OPTIONS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -Djava.security.egd=file:/dev/urandom"
VOLUME ["/app/data"]
EXPOSE 8080 2525
ENTRYPOINT ["java","-jar","/app/app.jar"]
