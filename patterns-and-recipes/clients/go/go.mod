module hurricache-recipes/clients/go

go 1.23

require (
	github.com/hurricache/hurricache-go-client v0.2.0
)

// Local development: the Go client lives in the sibling repository.
replace github.com/hurricache/hurricache-go-client => /ext/hurricache-go-client
