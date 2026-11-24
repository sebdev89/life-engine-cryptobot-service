# syntax=docker/dockerfile:1
# cryptobot-service — multi-stage build (Maven 3.9 + JRE 21 alpine). Build context: this repo.
#
# Misma forma que life-engine-runtime: es la imagen que publica CI (docker-publish) y
# la que consume uat-compose por digest. El módulo `signer/` tiene su propio pom y su propia
# imagen; no entra acá.

# ── Stage 1: compile ─────────────────────────────────────────────────────────
# KAN-1771 (multi-arch): Maven corre SIEMPRE en la arquitectura del builder ($BUILDPLATFORM); el jar
# no depende de la CPU. Sin esto `--platform linux/arm64` correría Maven bajo QEMU (~10x más lento).
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q -ntp dependency:go-offline || true
COPY src ./src
RUN mvn -B -q -ntp -DskipTests package

# ── Stage 2: runtime ─────────────────────────────────────────────────────────
# alpine y no ubuntu: los healthcheck de los compose de UAT/prod usan `wget` (igual que los
# otros seis servicios) y `eclipse-temurin:21-jre` (ubuntu) no trae wget ni curl.
FROM eclipse-temurin:21-jre-alpine AS runtime

# Identidad de build para /actuator/info. El contexto copia sólo src/
# (sin .git), así que git-commit-id no genera git.properties: CI pasa los datos reales como
# build-args y BuildIdentityResolver los prefiere (identity.git.* en application.yml).
# Son hechos de git, nunca secretos.
ARG GIT_COMMIT=""
ARG GIT_BRANCH=""
ARG GIT_COMMIT_TIME=""
ENV GIT_COMMIT=${GIT_COMMIT} \
    GIT_BRANCH=${GIT_BRANCH} \
    GIT_COMMIT_TIME=${GIT_COMMIT_TIME}

# la imagen lleva su propio commit como label (life-engine.commit / life-engine.version,
# el mismo par que Compose y los manifiestos), para que "qué commit es esto" se lea de la imagen y
# no de un valor copiado a mano. En CI los estampa metadata-action (sha corto); en un build local
# (docker compose --build) salen de GIT_COMMIT (sin .git en el contexto). Vacío si no hay dato.
ARG GIT_COMMIT_SHORT=""
LABEL life-engine.commit="${GIT_COMMIT_SHORT}" \
      life-engine.version="${GIT_COMMIT_SHORT:+sha-}${GIT_COMMIT_SHORT}"

# KAN-1771: la etapa final no ejecuta ningún RUN (sólo COPY/metadata) para que buildx arme arm64 sin
# emulación. uid:gid numéricos 10001:10001 = lo que impone k8s (runAsUser/fsGroup 10001) y satisfacen
# runAsNonRoot sin /etc/passwd. Agregar un RUN acá vuelve a necesitar QEMU para arm64.
USER 10001:10001
WORKDIR /app

COPY --from=build /src/target/cryptobot-service-*.jar app.jar

EXPOSE 8091

HEALTHCHECK --interval=15s --timeout=5s --start-period=90s --retries=5 \
  CMD wget -qO- http://localhost:8091/actuator/health || exit 1

ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
