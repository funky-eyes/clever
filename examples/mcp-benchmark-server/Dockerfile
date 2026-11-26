FROM azul/zulu-openjdk:25
WORKDIR /app
COPY target/mcp-benchmark-server-0.3.42-SNAPSHOT.jar /app/demo.jar
EXPOSE 18081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/demo.jar"]
