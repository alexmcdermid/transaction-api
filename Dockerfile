FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
# Maven Central rate limits shared CI runners with 429s. The default 3 retries give up after 30 seconds.
RUN mvn -B -DskipTests \
    -Daether.connector.http.retryHandler.count=6 \
    -Daether.connector.http.retryHandler.interval=10000 \
    package spring-boot:repackage \
 && JAR="$(ls -1 target/*.jar | grep -v '\.original$' | head -n 1)" \
 && cp "$JAR" /app/app.jar

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/app.jar /app/app.jar
EXPOSE 8080
CMD ["java", "-jar", "/app/app.jar"]
