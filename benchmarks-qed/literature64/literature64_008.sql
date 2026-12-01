CREATE TABLE R (
    A int,
    B int,
    C int
);

SELECT X.B AS XB FROM R X WHERE X.A = 5 AND X.C < 1;

SELECT X.B AS XB FROM R X WHERE X.A < 10;
