# 멀티 스테이지: 빌드는 JDK 21, 실행은 JRE 21 (alpine). 비루트 사용자로 돈다.
# 빌드: docker build -t prot-spring .
# 실행: docker run --env-file <환경 파일> -p 127.0.0.1:8080:8080 prot-spring   (밖에서 닿지 않게 호스트 주소를 지정한다. 환경 변수 목록은 deploy/README.md, 점검은 deploy/preflight.sh)
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
# 의존성 층을 따로 둬서 소스만 바뀌면 다시 받지 않게 한다
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies > /dev/null 2>&1 || true
COPY src src
RUN ./gradlew --no-daemon bootJar -x test && cp build/libs/*-SNAPSHOT.jar /app.jar

FROM eclipse-temurin:21-jre-alpine
# 사진 경량본(WebP)을 만드는 cwebp (libwebp-tools). 없으면 경량본 없이 원본만 둔다
RUN apk add --no-cache libwebp-tools
RUN addgroup -S prot && adduser -S -G prot -H -s /sbin/nologin prot
WORKDIR /app
COPY --from=build /app.jar /app/app.jar
USER prot
# 컨테이너 메모리의 50% 를 힙 상한으로 (힙 밖 메모리가 약 200MiB 라 1GiB 컨테이너 기준 값. 512MiB 는 부하를 오래 주면 OOM 킬이 나 권장하지 않는다), 메모리가 모자라 죽으면 재시작되게 바로 종료한다. 값은 환경 변수 JAVA_OPTS 로 바꾼다 (deploy/README.md 의 권장값 참고)
ENV JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError -Duser.timezone=Asia/Seoul" \
    SERVER_PORT=8080
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=3 \
  CMD wget -q -O - "http://127.0.0.1:${SERVER_PORT}/actuator/health" | grep -q '"UP"' || exit 1
# exec 로 java 가 PID 1 이 되어야 SIGTERM 이 그대로 전달돼 정상 종료한다
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
