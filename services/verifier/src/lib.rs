//! DIFME verifier node (ADR-036 §5, ADR-037): the independent clearinghouse that judges a provider's artifact
//! against a TaskSpec with the kernel the spec pins, and answers with a receipt signed by a key held in the
//! emulated TEE, carrying the node's EAT. See `kernels` for the verdict rules and `receipt` for the formats.

pub mod confidential;
pub mod jcs;
pub mod kernels;
pub mod receipt;
pub mod service;
pub mod sexp;
pub mod sign;
pub mod spec;
pub mod tools;
