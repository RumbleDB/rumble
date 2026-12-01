(:JIQS: ShouldRun; Output="FOJS0005":)
(: An xs:string outside the supported duplicates policies is an invalid option.
   https://www.w3.org/TR/xpath-functions-31/#func-map-merge :)
try {
    map:merge(
        (map {"k": 1}, map {"k": 2}),
        map {"duplicates": "invalid"}
    )?k
} catch * {
    local-name-from-QName($err:code)
}
