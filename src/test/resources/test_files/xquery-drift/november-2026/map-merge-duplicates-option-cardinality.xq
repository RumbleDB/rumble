(:JIQS: ShouldCrash; ErrorCode="XPTY0004":)
(: The duplicates option has type xs:string, which requires a singleton.
   https://www.w3.org/TR/xpath-functions-31/#func-map-merge
   https://www.w3.org/TR/xpath-functions-31/#options :)
map:merge(
    (map {"k": 1}, map {"k": 2}),
    map {"duplicates": ("use-last", "use-first")}
)?k
