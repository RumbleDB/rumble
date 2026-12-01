(:JIQS: ShouldRun; Output="2":)
(: Index-of uses eq semantics, including the implicit timezone for unzoned values.
   Reproduce the failure with a non-UTC JVM timezone.
   https://www.w3.org/TR/xpath-functions-31/#func-index-of :)
let $local := xs:dateTime("2001-02-03T04:05:06")
let $zoned := adjust-dateTime-to-timezone($local, implicit-timezone())
return index-of((xs:dateTime("2000-01-01T00:00:00Z"), $local), $zoned)
