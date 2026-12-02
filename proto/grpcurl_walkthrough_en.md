# Call HurriCache with grpcurl

Use Docker with Compose and curl to call the gRPC service from Bash or PowerShell.
Compose starts a disposable HurriCache 26.48 standalone node and runs grpcurl in
the node's network namespace. The endpoint uses plaintext on the container's
loopback interface. Compose publishes no ports on the host. See the [Compose file](grpcurl/compose.yaml).

## 1. Download the schema and start the node

From the root of this repository, run the commands below. In Windows PowerShell,
use `curl.exe` in place of `curl`. The download takes `cache.proto` from a fixed
revision of the Java client repository. The files in `target/` are ignored by Git.

```sh
cd proto/grpcurl
curl --fail --location --create-dirs --output target/cache.proto https://raw.githubusercontent.com/hurricache/hurricache-java-client/f724e41959f3f3465191dca5ab67b0c5dcf66f0a/src/main/proto/cache.proto
docker compose up -d cache
docker compose logs --follow cache
```

Wait for `FastCache Server started on 127.0.0.1:50000`, then press Ctrl+C to exit
the log view. Run the remaining commands from `proto/grpcurl/`.

The grpcurl container mounts the downloaded file at `/protos/cache.proto`. List
methods from that schema to see the service and method names. Supplying the
schema lets grpcurl work without server reflection.

```sh
docker compose run --rm -T grpcurl -import-path /protos -proto cache.proto list hurricache.HurriCacheGrpcService
```

## 2. Create and read a key

The example stores the UTF-8 bytes for `hello HurriCache` under `grpcurl:hello`.
In Protobuf JSON, `bytes` fields use Base64. The `size` fields count decoded
bytes, so the key has size 13 and the value has size 16. The create request sets
`valueType` to `BYTES`. Both calls pass a JSON file to grpcurl through standard
input with `-d '@'`. See [create.json](grpcurl/create.json) and [key.json](grpcurl/key.json).

```sh
cat create.json | docker compose run --rm -T grpcurl -plaintext -import-path /protos -proto cache.proto -d '@' 127.0.0.1:50000 hurricache.HurriCacheGrpcService/createKeyValue
cat key.json | docker compose run --rm -T grpcurl -plaintext -import-path /protos -proto cache.proto -d '@' 127.0.0.1:50000 hurricache.HurriCacheGrpcService/getValue
```

`createKeyValue` returns a `keyHint` with the computed hashes. In the
`getValue` response, `valueUnordered.value.payload` is
`aGVsbG8gSHVycmlDYWNoZQ==`, which decodes to `hello HurriCache`.

The example uses the standalone server's receive time for write timestamps.
See section 4.8 for how client implementations send `x-hc-client-ts-bin`.
[gRPC API reference](cache_proto_client_api_en.md)

## 3. Remove the key and verify the status

```sh
cat key.json | docker compose run --rm -T grpcurl -plaintext -import-path /protos -proto cache.proto -d '@' 127.0.0.1:50000 hurricache.HurriCacheGrpcService/remove
cat key.json | docker compose run --rm -T grpcurl -plaintext -import-path /protos -proto cache.proto -d '@' 127.0.0.1:50000 hurricache.HurriCacheGrpcService/getValue
```

`remove` returns `{"value": true}`. The following read intentionally exits
with a nonzero status and prints `Code: NotFound`, the grpcurl rendering of
gRPC `NOT_FOUND`.

## 4. Stop the node

```sh
docker compose down
```
