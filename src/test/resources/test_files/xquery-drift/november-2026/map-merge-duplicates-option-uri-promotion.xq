(:JIQS: ShouldRun; Output="2":)
(: Function conversion promotes the xs:anyURI option value to xs:string.
   https://www.w3.org/TR/xpath-functions-31/#func-map-merge
   https://www.w3.org/TR/xpath-functions-31/#options
   https://www.w3.org/TR/xquery-31/#id-function-conversion-rules :)
map:merge(
    (map {"k": 1}, map {"k": 2}),
    map {"duplicates": xs:anyURI("use-last")}
)?k
