# VeriRun

A web-based Verilog simulation platform that uses Verilator to run simulations in a containerized environment.

## Prerequisites

- Java 21
- Docker
- PostgreSQL
- Redis
- S3-compatible storage

## Simulator image

The worker runs every job in a Verilator image. Build it from the repository root:

```bash
docker build -t verirun/verilator-uvm:5.054-1 verirun/docker
```

## Backend

Configure your database, Redis, and AWS credentials in `src/main/resources/application.properties`, set the `JWT_SECRET` environment variable, then run:

```bash
./mvnw spring-boot:run
```

## Frontend

```bash
cd verirun-frontend
npm install
npm run dev
```
