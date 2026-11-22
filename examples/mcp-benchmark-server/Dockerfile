FROM azul/zulu-openjdk:25
WORKDIR /app
COPY target/mcp-benchmark-server-1.0.0.jar /app/demo.jar
EXPOSE 18081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/demo.jar"]
