(:JIQS: ShouldRun; Output="16":)
(: Section 9.8.4.4 reduces 2016 modulo 1000. The single mandatory
   digit in ##0 allows the result 16 without a leading zero.
   https://www.w3.org/TR/xpath-functions-31/#func-format-date :)
format-date(xs:date("2016-01-01"), "[Y##0]")
