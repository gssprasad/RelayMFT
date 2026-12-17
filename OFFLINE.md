# Offline build

Use the offline ZIP with JDK 21, Maven 3.9 and OpenSSL available locally. Extract it to a writable directory and run the following from the folder containing pom.xml. The bundled repository supplies Maven dependencies. The generated credentials are for tests only.

```sh
MFT_KEY="$(openssl rand -base64 32)" MFT_ADMIN_PASSWORD="$(openssl rand -hex 16)" \
  mvn -o -Dmaven.repo.local="$PWD/repository" clean package
```

The executable is target/mft-2.0.jar. The offline package includes a prebuilt copy under prebuilt. Follow README.md to configure persistent credentials for a fresh instance. Preserve the existing MFT_KEY for existing data. Do not point a second deployment at live folders.

The default suite skips external services and the large disk test. Set RELAY_TEST_LARGE=true to include the local 2 GiB test with sufficient disk space. Use dedicated disposable servers for integration tests. The Maven cache does not supply Docker images, a JDK, Maven or external services. The regular Dockerfile uses its own Maven cache.

An offline ZIP made before the move to Spring Boot 4.1 does not contain the libraries this version needs. Build once online, or make a new ZIP from a machine that has.
