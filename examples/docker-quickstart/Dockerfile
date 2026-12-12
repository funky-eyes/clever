# Local demonstration only. The installed JVM archive remains byte-for-byte
# the published 0.3.42 candidate; this Dockerfile does not compile Clever.
FROM ghcr.io/graalvm/jdk-community:25i4-25.0.4.1.1@sha256:3508f7c5ad1e211f353e3a90f5de263574c4b09e40635fdf5a6e5952241f605b

RUN microdnf install -y python3 tar gzip && microdnf clean all

COPY clever-0.3.42-jvm.tar.gz /tmp/clever-0.3.42-jvm.tar.gz
RUN echo 'ec99d0c8ec34e99df8fd90872f14100a7d0d41ff9ec2b8cd3866b194c1e2352c  /tmp/clever-0.3.42-jvm.tar.gz' | sha256sum -c - \
    && mkdir -p /opt/clever /opt/clever-demo \
    && tar -xzf /tmp/clever-0.3.42-jvm.tar.gz -C /opt/clever --strip-components=1 \
    && rm /tmp/clever-0.3.42-jvm.tar.gz \
    && chown -R 10001:10001 /opt/clever /opt/clever-demo

COPY --chown=10001:10001 demo.py inventory.py /opt/clever-demo/
WORKDIR /opt/clever
USER 10001:10001
ENV HOME=/tmp
EXPOSE 6011
HEALTHCHECK --interval=5s --timeout=3s --start-period=90s --retries=3 CMD ["python3", "/opt/clever-demo/demo.py", "--health"]
ENTRYPOINT ["python3", "/opt/clever-demo/demo.py"]
