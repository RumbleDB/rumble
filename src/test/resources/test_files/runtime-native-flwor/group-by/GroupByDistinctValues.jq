(:JIQS: ShouldRun; Output="({ "key" : 0, "values" : [ 1, 2 ] }, { "key" : 1, "values" : [ 3 ] })" :)
for $row in annotate(
  ({ "key" : 0, "value" : 2 }, { "key" : 0, "value" : 1 }, { "key" : 0, "value" : 2 },
   { "key" : 1, "value" : 3 }, { "key" : 1, "value" : 3 }),
  { "key" : "integer", "value" : "integer" }
)
let $value as integer := $row.value
group by $key := $row.key
let $distinct := distinct-values($value)
order by $key
return { "key" : $key, "values" : [ sort($distinct) ] }
