# Image of the blog service for Kubernetes (SIS #4). The jar is built on the host first (./mvnw package -DskipTests),
# so the image build needs no Maven and takes seconds: scripts/k8s-up.sh does both.
FROM eclipse-temurin:21-jre-noble

RUN useradd --system --uid 10001 blog
WORKDIR /app
COPY target/blogplatform-0.0.1-SNAPSHOT.jar app.jar
USER 10001

# The JVM sizes itself from the container limits: heap = 75% of the memory limit (the rest is metaspace, threads,
# direct buffers). ExitOnOutOfMemoryError: a broken JVM exits and Kubernetes restarts the pod.
# G1 and 2 active processors explicitly: with a CPU limit below 2 the JVM sees one CPU and picks the Serial GC, whose
# stop-the-world pauses reached 2.8 s in the first K1 run (and every pause made the 50 ms Redis timeouts fire).
# Heap at half of the container limit: the rest is ~100 MB metaspace/code cache, the stacks of 200 request threads,
# G1's own structures and the kernel socket buffers of the open connections (they count against the limit too);
# with 75% the pods were OOM-killed under load while the heap itself was only half full.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
# exec: java is PID 1 and gets SIGTERM itself, so the graceful shutdown of Spring runs
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
