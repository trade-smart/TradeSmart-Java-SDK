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
FROM eclipse-temurin:17-jdk@sha256:7a0b2bc7e1372bb05ee361fb79e8a9e822df47343b8716253b3bbaa75060653e AS jdk17
# eclipse-temurin:21-jdk (jdk-21.0.13.1+2)
FROM eclipse-temurin:21-jdk@sha256:8ad118b146aa92da815b576441acd6b42b38236797ad0b6edc8c200b85bb0734 AS jdk21
# eclipse-temurin:25-jdk (jdk-25.0.5.1+2)
FROM eclipse-temurin:25-jdk@sha256:ce2ef9d2d67a68de5e196d4de9d743327c44a10b57fe02ec39f572c652cacfd3 AS jdk25
# eclipse-temurin:27-jdk (jdk-27.0.1.1+4)
FROM eclipse-temurin:27-jdk@sha256:f67511a7888677dbc4fb64ee6f17f9237c24d2b110f65a61716a3b516b6b3fa8 AS jdk27

FROM jdk${JDK}

# Tests read shared vectors from ../specifications, so the SDK lives one level below /repo.
WORKDIR /repo/sdk-java

CMD ["./mvnw", "-o", "test"]
