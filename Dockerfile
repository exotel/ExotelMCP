FROM eclipse-temurin:17-jdk-alpine AS build
WORKDIR /app
COPY pom.xml mvnw ./
COPY .mvn .mvn
RUN chmod +x mvnw && ./mvnw dependency:go-offline -B
COPY src src
RUN ./mvnw package -DskipTests -B

FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
RUN addgroup -S -g 10001 app && adduser -S -D -H -u 10001 -G app -s /sbin/nologin app
COPY --from=build /app/target/*.jar app.jar
RUN mkdir -p /app/data /app/logs && chown -R app:app /app/data /app/logs
USER 10001:10001
EXPOSE 8080
# /healthz is the only path served without credentials; it answers a constant "ok".
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD wget -q -O - --timeout=3 http://localhost:8080/healthz | grep -qx ok
ENTRYPOINT ["java", "-jar", "app.jar"]
