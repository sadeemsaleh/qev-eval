CREATE TABLE R (
    A int,
    B int
);

SELECT X.A + X.B, X.A/X.B AS A FROM R X;

SELECT Y.A + Y.B, Y.A/Y.B AS A FROM R Y;
