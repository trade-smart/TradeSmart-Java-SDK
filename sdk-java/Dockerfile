# Development image for the TradeSmart Java SDK: a Temurin JDK and nothing else. Maven comes from
# the Maven Wrapper (./mvnw), and the Maven repository lives in the `m2` named volume of
# compose.yaml, so nothing is installed on the host. compose.yaml mounts the repository over /repo
# at run time, so code changes need no rebuild.
#
# Each JDK's base image is pinned by digest (the tag stays in the reference, and the JDK release
# it held when pinned is in the comment); Dependabot's docker ecosystem proposes digest updates.
# The JDK build argument picks one stage; BuildKit pulls only the stage it uses.
ARG JDK=25

# eclipse-temurin:17-jdk (jdk-17.0.21.1+2)
FROM eclipse-temurin:17-jdk@sha256:0a05b81b23c4695bbf6bfcd057feb642db27709891e77b97eedfd564800b4ffe AS jdk17
# eclipse-temurin:21-jdk (jdk-21.0.13.1+2)
FROM eclipse-temurin:21-jdk@sha256:c861c938f5ca89b5f2c22ac53d1dc270a1b029bace4fbccb6aa7966d569656d0 AS jdk21
# eclipse-temurin:25-jdk (jdk-25.0.5.1+2)
FROM eclipse-temurin:25-jdk@sha256:eb239215d8ac266fa3bee3a79b24274dcfb53ce7e762d24d2147685435b1aaec AS jdk25
# eclipse-temurin:27-jdk (jdk-27.0.1.1+4)
FROM eclipse-temurin:27-jdk@sha256:efb718e704212897cae823d91ac5cc9ce4597419c39449299faee2eadbc8294a AS jdk27

FROM jdk${JDK}

# Tests read shared vectors from ../specifications, so the SDK lives one level below /repo.
WORKDIR /repo/sdk-java

CMD ["./mvnw", "-o", "test"]
