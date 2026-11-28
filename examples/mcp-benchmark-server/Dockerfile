FROM ghcr.io/graalvm/jdk-community:25i4-25.0.4.1.1
WORKDIR /app
COPY target/mcp-benchmark-server-0.3.42-SNAPSHOT.jar /app/demo.jar
EXPOSE 18081
ENTRYPOINT ["java", "-XX:+UseZGC", "-Xms1300m", "-Xmx1300m", "-jar", "/app/demo.jar"]
