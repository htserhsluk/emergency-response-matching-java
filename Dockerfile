FROM eclipse-temurin:21-jre
WORKDIR /app
RUN mkdir -p /control && chown 65532:65532 /control
COPY target/erm.jar /app/erm.jar
USER 65532:65532
ENTRYPOINT ["java","-XX:ActiveProcessorCount=2","-XX:MaxRAMPercentage=45","-XX:+UseSerialGC","-Djava.security.egd=file:/dev/urandom","-jar","/app/erm.jar"]
