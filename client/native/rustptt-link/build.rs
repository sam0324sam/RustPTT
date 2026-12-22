// Compiles shared/proto/Mumble.proto (the one message definition the server also compiles)
// with protox, so no protoc binary is needed.
fn main() -> Result<(), Box<dyn std::error::Error>> {
    let proto_dir = "../../../shared/proto";
    let proto = format!("{proto_dir}/Mumble.proto");
    println!("cargo:rerun-if-changed={proto}");
    let fds = protox::compile([&proto], [proto_dir])?;
    prost_build::Config::new().compile_fds(fds)?;
    Ok(())
}
