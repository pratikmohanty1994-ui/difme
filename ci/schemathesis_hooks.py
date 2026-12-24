"""Schemathesis sends a signed request (application/jose, api/openapi/aa-confidential.openapi.yaml) as its plain text."""
import schemathesis

schemathesis.serializer.alias("application/jose", "text/plain")
