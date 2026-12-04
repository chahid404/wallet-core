FROM eclipse-temurin:21-jdk AS build
WORKDIR /build
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY src/main src/main
RUN ./mvnw -B -q package -DskipTests

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 walletcore
USER walletcore
COPY --from=build /build/target/*.jar /app/wallet-core.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/wallet-core.jar"]
