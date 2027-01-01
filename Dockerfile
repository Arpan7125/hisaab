FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -ntp -q dependency:go-offline
COPY src src
RUN mvn -B -ntp -q package -DskipTests

FROM eclipse-temurin:21-jre
COPY --from=build /src/target/hisaab.jar /app/hisaab.jar
USER nobody
ENV HISAAB_ADDRESS=0.0.0.0
EXPOSE 8080
# exec, so that a stop signal reaches Java. JAVA_OPTS sets the memory on small hosts.
ENTRYPOINT ["sh", "-c", "exec java -XX:+ExitOnOutOfMemoryError $JAVA_OPTS -jar /app/hisaab.jar"]
