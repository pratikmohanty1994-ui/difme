//! Prints the Blake3 pin of a plug-in component (what a manifest's `blake3` field holds), and its SHA-256 on stderr.
fn main() -> Result<(), Box<dyn std::error::Error>> {
    let path = std::env::args().nth(1).ok_or("usage: plugin-pin <component.wasm>")?;
    let bytes = std::fs::read(&path)?;
    println!("{}", difme_wasi_host::blake3_hex(&bytes));
    eprintln!("sha256 {}", difme_wasi_host::sha256_hex(&bytes));
    Ok(())
}
