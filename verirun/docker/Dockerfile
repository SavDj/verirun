ARG UBUNTU_IMAGE=ubuntu:24.04@sha256:562111b88caa79c71391c0c4d3c2114a7d5c35915c20561fd893cb1e07929e6b

FROM ${UBUNTU_IMAGE} AS verilator-build

ARG VERILATOR_VERSION=v5.054
ARG VERILATOR_COMMIT=bbb60a403932a9f695cb6ff001ceb73de6ad9234

RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    autoconf bison ca-certificates flex g++ git help2man libfl-dev liblz4-dev make perl python3 zlib1g-dev && \
    rm -rf /var/lib/apt/lists/*

RUN git clone --depth 1 --branch "$VERILATOR_VERSION" https://github.com/verilator/verilator /tmp/verilator && \
    cd /tmp/verilator && \
    test "$(git rev-parse HEAD)" = "$VERILATOR_COMMIT" && \
    autoconf && ./configure --prefix=/opt/verilator && \
    make -j"$(nproc)" && make install

FROM ${UBUNTU_IMAGE} AS uvm

ADD --checksum=sha256:60466406956e4a6f1101198b1b6459f829ba0bae72c8850b7dac24cd79ecc466 \
    https://www.accellera.org/images/downloads/standards/uvm/Accellera-1800.2-2017-1.0.tar.gz /tmp/uvm.tar.gz

RUN mkdir /uvm && tar --no-same-owner -xzf /tmp/uvm.tar.gz -C /uvm

FROM ${UBUNTU_IMAGE}

RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    g++ liblz4-dev make perl python3 zlib1g-dev && \
    rm -rf /var/lib/apt/lists/*

COPY --from=verilator-build /opt/verilator /opt/verilator
COPY --from=uvm /uvm /uvm

ENV PATH=/opt/verilator/bin:$PATH
ENV UVM_HOME=/uvm/1800.2-2017-1.0/src

RUN verilator --version && \
    test -r "$UVM_HOME/uvm_pkg.sv" && \
    test -r "$UVM_HOME/uvm_macros.svh"

USER ubuntu
WORKDIR /workspace

CMD ["bash"]
