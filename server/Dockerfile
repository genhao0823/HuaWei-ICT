# cloide-shell Server 多阶段构建：Maven 构建 → JRE 运行（非 root）
# 遵循 docker-standards：官方镜像固定版本、多阶段、只拷贝产物、专用用户。

# 构建阶段
FROM maven:3.9.9-eclipse-temurin-21-alpine AS builder
WORKDIR /build
# 构建期专用 Maven 镜像（阿里云，仅本阶段使用，不进运行时镜像）。
COPY .docker/settings.xml /root/.m2/settings.xml
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

# 运行阶段
FROM eclipse-temurin:21-jre-alpine
# /var/lib/cloide 归进程用户所有：制品目录和源码同步的 bundle 目录（后端审计 #25）都在它下面。
RUN addgroup -S cloide && adduser -S -G cloide cloide \
    && mkdir -p /var/lib/cloide/artifacts /var/lib/cloide/source-bundles \
    && chown -R cloide:cloide /var/lib/cloide
WORKDIR /app
# 源码同步的 bundle 目录。相对路径会落到 /app 下，那里只读；镜像里的默认值是绝对路径。
ENV SOURCE_BUNDLE_DIRECTORY=/var/lib/cloide/source-bundles
# 通配符只匹配 fat jar（spring-boot 的 .jar.original 不满足 *.jar），解除 jar 名与版本的锁步。
COPY --from=builder /build/target/*.jar app.jar
USER cloide
EXPOSE 18080
ENTRYPOINT ["java", "-jar", "app.jar"]
