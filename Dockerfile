# ---- build stage ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

# pom.xml requires a registered JDK 21 (vendor temurin) toolchain and fails without one.
# Register this image's own JDK so the build uses exactly the JDK it runs on.
RUN mkdir -p /root/.m2 && printf '%s' \
  "<toolchains><toolchain><type>jdk</type><provides><version>21</version><vendor>temurin</vendor></provides><configuration><jdkHome>${JAVA_HOME}</jdkHome></configuration></toolchain></toolchains>" \
  > /root/.m2/toolchains.xml

# Download dependencies first so code changes don't re-download them.
COPY pom.xml .
RUN mvn -q -B dependency:go-offline

COPY src ./src
# The integration tests use Testcontainers, which needs Docker and can't run inside an
# image build. Run them locally or in CI; the image build only packages the app.
RUN mvn -q -B package -DskipTests

# ---- run stage ----
FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --system --uid 1001 app
COPY --from=build /app/target/*.jar app.jar
USER app

# Small hosting plans have little memory; let the JVM size its heap from the container limit.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
EXPOSE 8080

# Render (and most hosts) pass the port to listen on in $PORT.
# If the database is given as separate parts (DB_HOST/DB_PORT/DB_NAME, as render.yaml does),
# build the JDBC URL from them; otherwise DB_URL from the environment is used as-is.
ENTRYPOINT ["sh", "-c", "if [ -n \"$DB_HOST\" ]; then export DB_URL=\"jdbc:postgresql://$DB_HOST:${DB_PORT:-5432}/$DB_NAME\"; fi; exec java -Dserver.port=${PORT:-8080} -jar app.jar"]
