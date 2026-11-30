(:JIQS: ShouldRun; Output="x":)
(: The backreference to the unmatched optional group matches an empty string.
   https://www.w3.org/TR/xpath-functions-31/#regex-syntax
   https://www.w3.org/TR/xpath-functions-31/#func-replace :)
replace("b", "^(a)?b\1$", "x")
