FROM eclipse-temurin:25-jre-jammy

WORKDIR /app

ARG JAR_FILE=target/stellar-enclosure-component-dynamic-thread-pool-admin.jar
COPY ${JAR_FILE} /app/app.jar

RUN groupadd --system appuser && useradd --system --gid appuser --home-dir /app appuser \
    && mkdir -p /app/data/log \
    && chown -R appuser:appuser /app

USER appuser

ENV JAVA_OPTS="-XX:InitialRAMPercentage=50.0 -XX:MaxRAMPercentage=75.0"
ENV SPRING_PROFILES_ACTIVE="prod"

EXPOSE 8089

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -jar /app/app.jar --spring.profiles.active=${SPRING_PROFILES_ACTIVE}"]
