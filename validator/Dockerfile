# cryptobot-validator — a process that is not the agent. Attestation key mounted read-only; never bake it in.
# KAN-1771 (multi-arch): Maven corre SIEMPRE en la arquitectura del builder ($BUILDPLATFORM); el jar
# no depende de la CPU. Sin esto `--platform linux/arm64` correría Maven bajo QEMU (~10x más lento).
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q -ntp dependency:go-offline || true
COPY src ./src
RUN mvn -B -q -ntp -DskipTests package

# alpine, like the service image: the compose healthchecks use wget.
FROM eclipse-temurin:21-jre-alpine
# Identidad de build (misma forma que el Dockerfile del servicio): el contexto copia
# sólo src/ (sin .git), así que CI pasa el commit real como build-args y queda en el entorno
# para /actuator/info y para los logs (commitSha). Son hechos de git, nunca secretos.
ARG GIT_COMMIT=""
ARG GIT_BRANCH=""
ARG GIT_COMMIT_TIME=""
ENV GIT_COMMIT=${GIT_COMMIT} \
    GIT_BRANCH=${GIT_BRANCH} \
    GIT_COMMIT_TIME=${GIT_COMMIT_TIME}
# KAN-1771: la etapa final no ejecuta ningún RUN (sólo COPY/metadata) para que buildx arme arm64 sin
# emulación. uid:gid numéricos 10003:10003 = lo que impone k8s (runAsUser/fsGroup 10003) y satisfacen
# runAsNonRoot sin /etc/passwd. Agregar un RUN acá vuelve a necesitar QEMU para arm64.
WORKDIR /app
COPY --from=build /src/target/cryptobot-validator-*.jar app.jar
USER 10003:10003
EXPOSE 8097
HEALTHCHECK --interval=10s --timeout=5s --start-period=40s --retries=5 \
  CMD wget -qO- http://localhost:8097/actuator/health || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "/app/app.jar"]
