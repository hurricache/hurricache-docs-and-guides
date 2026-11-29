module hurricache-recipes/examples/go

go 1.26.0

require (
	github.com/hurricache/hurricache-go-client v0.2.0
	google.golang.org/grpc v1.83.0
	hurricache-recipes/clients/go v0.0.0
)

require (
	github.com/pierrec/lz4/v4 v4.1.31 // indirect
	golang.org/x/net v0.55.0 // indirect
	golang.org/x/sys v0.45.0 // indirect
	golang.org/x/text v0.37.0 // indirect
	google.golang.org/genproto/googleapis/rpc v0.0.0-20260526163538-3dc84a4a5aaa // indirect
	google.golang.org/protobuf v1.36.11 // indirect
)

replace (
	github.com/hurricache/hurricache-go-client => /ext/hurricache-go-client
	hurricache-recipes/clients/go => ../../clients/go
)
