CREATE TABLE R1 (
    A int,
    B int
);

CREATE TABLE R2 (
    A int,
    B int,
    PRIMARY KEY (A)
);

SELECT Z.A, Z.B FROM R1 X, R2 Y, R2 Z WHERE X.A = Y.A AND Y.A = Z.A AND X.A = Z.A AND Y.B = Z.B;

SELECT Z.A, Z.B FROM R1 X, R2 Y, R2 Z WHERE X.A = Y.A AND Y.A = Z.A AND X.A = Z.A;
