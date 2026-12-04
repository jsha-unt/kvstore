FROM maven:3-eclipse-temurin-25 AS build
WORKDIR /app
COPY pom.xml .
# Cache deps in the layer before source changes
RUN mvn -B dependency:go-offline
COPY src src
COPY tests tests
RUN mvn -B package
RUN rm -r tests

FROM eclipse-temurin:25-jre
COPY --from=build /app/target/kvstore-*.jar /kvstore.jar
WORKDIR /data
ENTRYPOINT ["java", "-jar", "/kvstore.jar"]
