FROM alpine:3.24.4@sha256:f59abe656b692d901e184be3445e084786602108599d2a51d229c0f5a48c71bf AS alpine

FROM alpine AS cli82
ADD --checksum=sha256:c02e85e6cafb85d458d3dac497cb6a75d66d7fc69fa8a4779e9b64afb22e94c5 https://github.com/hapifhir/hapi-fhir/releases/download/v8.2.0/hapi-fhir-8.2.0-cli.zip /cli.zip
RUN unzip /cli.zip hapi-fhir-cli.jar

FROM alpine AS cli9
ADD --checksum=sha256:6b01d731840b53e374894c19c122f832e8c47a964c334708ffd417afca37ba6e https://github.com/hapifhir/hapi-fhir/releases/download/v9.0.0/hapi-fhir-9.0.0-cli.zip /cli.zip
RUN unzip /cli.zip hapi-fhir-cli.jar

FROM alpine AS runtime
RUN apk add --no-cache openjdk17-jre-headless bash postgresql18-client
USER 65532:65532

# Only the disposable CI database needs the old CLI.
FROM runtime AS baseline
COPY --from=cli82 /hapi-fhir-cli.jar /
ENTRYPOINT ["java", "-jar", "/hapi-fhir-cli.jar", "migrate-database"]

FROM runtime AS migration
COPY --from=cli9 /hapi-fhir-cli.jar /
COPY src/main/resources/nl/koppeltaal/hapi/require-hapi-9.sql /
COPY docker/migration/migrate.sh /
ENTRYPOINT ["bash", "/migrate.sh"]
