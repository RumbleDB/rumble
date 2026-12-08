(:JIQS: ShouldRun; Output="{ "decimals" : [ 1.25, 2.5 ], "booleans" : [ false, true ], "strings" : [ "A", "a" ], "caseInsensitive" : 1, "missing" : [ ] }" :)
for $row in annotate(
  ({ "key" : 1, "decimal" : 1.25, "boolean" : true, "string" : "a" },
   { "key" : 1, "decimal" : 1.25, "boolean" : true, "string" : "a" },
   { "key" : 1, "decimal" : 2.5, "boolean" : false, "string" : "A" }),
  { "key" : "integer", "decimal" : "decimal", "boolean" : "boolean", "string" : "string", "missing" : "integer" }
)
let $decimal as decimal := $row.decimal
let $boolean as boolean := $row.boolean
let $string as string := $row.string
let $missing as integer? := $row.missing
group by $key := $row.key
let $decimals := distinct-values($decimal)
let $booleans := distinct-values($boolean)
let $strings := distinct-values($string)
let $caseInsensitive := distinct-values($string, "http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive")
let $missingValues := distinct-values($missing)
return {
  "decimals" : [ sort($decimals) ],
  "booleans" : [ sort($booleans) ],
  "strings" : [ sort($strings) ],
  "caseInsensitive" : count($caseInsensitive),
  "missing" : [ $missingValues ]
}
