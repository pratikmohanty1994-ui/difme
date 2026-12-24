# API contracts (PDF §5.10) — contract-first

| Spec | Standard | File | CI gate |
|---|---|---|---|
| Sync REST | OpenAPI 3.1 (ADR-002) | `openapi/difme.openapi.yaml` | Spectral lint + oasdiff breaking-change block |
| VC, mandates, eSign, OVSE (ADR-034) | OpenAPI 3.1, OpenID4VCI 1.0 | `openapi/vc-mandate.openapi.yaml` | Spectral lint |
| TaskSpec market (ADR-036) | OpenAPI 3.1 | `openapi/taskspec.openapi.yaml` | Spectral lint |
| Mandate / TaskSpec / receipt documents | JSON Schema 2020-12 | `jsonschema/*.json` | ajv compile + `jsonschema/check.sh` (examples valid; Aadhaar-number, private-key and missing-principal examples refused) |
| Verifier clearinghouse (ADR-036) | proto3 + Buf | `proto/difme/verifier/v1/verifier.proto` | `buf lint` |
| gRPC | proto3 + Buf | `proto/difme/**` | `buf lint` + `buf breaking` |
| Async events | AsyncAPI 3.0 | `asyncapi/difme.asyncapi.yaml` | `asyncapi validate` |
| Event envelope | CloudEvents 1.0 | `cloudevents/envelope.schema.json` | ajv compile |
| Back-office query | GraphQL SDL | `graphql/backoffice.graphql` | Schema builds (graphql-js) |
| Event payloads | Avro | `avro/*.avsc` | Parses |

A spec change goes in with, or before, the code that implements it.

On a cluster, the job `publish-contracts` (`deploy/platform/streaming/apicurio/`) puts every file above in the schema registry (Apicurio, group `difme`) at each deployment. A contract that did not change adds no version. The registry refuses a change that breaks an earlier version (`BACKWARD_TRANSITIVE`) and the deployment then fails; JSON Schemas are exempt, because they carry their version in their name. Messages on Kafka are JSON and do not look the registry up. `ci/contracts-check.py` fails when a contract is missing from that list.
