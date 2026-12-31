# Local demonstration only. Recheck the exact input selected by run.sh.
FROM ghcr.io/graalvm/jdk-community:25i4-25.0.4.1.1@sha256:3508f7c5ad1e211f353e3a90f5de263574c4b09e40635fdf5a6e5952241f605b

RUN microdnf install -y python3 tar gzip && microdnf clean all

ARG CLEVER_SHA256
COPY clever-jvm.tar.gz /tmp/clever-jvm.tar.gz
RUN printf '%s  /tmp/clever-jvm.tar.gz\n' "$CLEVER_SHA256" | sha256sum -c - \
    && mkdir -p /opt/clever /opt/clever-demo \
    && tar -xzf /tmp/clever-jvm.tar.gz -C /opt/clever --strip-components=1 \
    && rm /tmp/clever-jvm.tar.gz \
    && chown -R 10001:10001 /opt/clever /opt/clever-demo

COPY --chown=10001:10001 demo.py inventory.py /opt/clever-demo/
WORKDIR /opt/clever
USER 10001:10001
ENV HOME=/tmp
EXPOSE 6011
HEALTHCHECK --interval=5s --timeout=3s --start-period=90s --retries=3 CMD ["python3", "/opt/clever-demo/demo.py", "--health"]
ENTRYPOINT ["python3", "/opt/clever-demo/demo.py"]
