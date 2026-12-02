FROM eclipse-temurin:17-jdk-alpine AS build
WORKDIR /src
COPY SigiloRelay.java .
RUN javac SigiloRelay.java

FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
COPY --from=build /src/*.class .
ENV RELAY_PORT=45922
EXPOSE 45922
ENTRYPOINT ["java", "-Xms16m", "-Xmx96m", "SigiloRelay"]
