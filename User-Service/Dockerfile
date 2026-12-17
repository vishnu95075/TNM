FROM eclipse-temurin:25-jre

MAINTAINER Vishnu Kumar

#Information
LABEL "org.opencontainers.image.author"="com.tns"

# Add the application's jar to the image
COPY target/User-Service-0.0.1-SNAPSHOT.jar User-Service-0.0.1-SNAPSHOT.jar

# Execute application
ENTRYPOINT ["java","-jar","User-Service-0.0.1-SNAPSHOT.jar"]