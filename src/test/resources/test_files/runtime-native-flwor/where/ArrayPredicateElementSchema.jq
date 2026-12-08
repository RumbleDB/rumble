(:JIQS: ShouldRun; Output="1" :)
for $event in parquet-file("../../../queries/native-array-predicate.parquet")
where count($event.jets[][$$.pt gt 40]) gt 1
return $event.id
