description = "Wow test matrix: the frame every matrix suite of Wow shares (rows by columns, one rule, a table of known differences)"

// The matrix frame (#7629) every matrix suite builds on: the runtime's version matrix, the HTTP entry and read
// matrices, and the query backends' matrix in :query-tck (#7612), which may depend on nothing but :query and this. It
// holds no knowledge of what a cell does, so it depends on nothing.
