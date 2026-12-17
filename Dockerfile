FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app
COPY pom.xml .
RUN mvn dependency:go-offline -q
COPY src src
RUN mvn clean package -DskipTests -q

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
COPY --from=builder /app/target/*.jar app.jar
EXPOSE 8080
# The container has ~0.5 GB. The JVM default heap is only 25% of that (~120 MB) and the rest sits
# unused by the heap. 40% gives ~190 MB of heap and leaves room for metaspace, threads and Netty.
# ExitOnOutOfMemoryError: a JVM that hit OOM keeps running with dead threads (Tomcat poller,
# HTTP selectors), so exit and let Railway restart it instead.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=40", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
