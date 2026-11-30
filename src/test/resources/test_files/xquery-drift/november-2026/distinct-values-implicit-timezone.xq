(:JIQS: ShouldRun; Output="1":)
(: The zoned and unzoned values compare equal using the implicit timezone.
   Reproduce the failure with a non-UTC JVM timezone.
   https://www.w3.org/TR/xpath-functions-31/#func-distinct-values :)
let $local := xs:dateTime("2001-02-03T04:05:06")
let $zoned := adjust-dateTime-to-timezone($local, implicit-timezone())
return count(distinct-values(($local, $zoned)))
