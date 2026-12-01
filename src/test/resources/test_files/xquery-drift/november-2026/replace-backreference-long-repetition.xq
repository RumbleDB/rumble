(:JIQS: ShouldRun; Output="x":)
(: A backreference to a repeated capture uses the last captured substring. :)
let $input := string-join((1 to 10000) ! "a")
return replace($input, "^(a)+\1$", "x")
