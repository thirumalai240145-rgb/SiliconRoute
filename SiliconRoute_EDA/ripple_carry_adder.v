module ripple_carry_adder (
    input wire [3:0] a,
    input wire [3:0] b,
    input wire cin,

    output wire [3:0] sum,
    output wire cout
);

    // Internal carry connections
    wire c1;
    wire c2;
    wire c3;

    // Full Adder 0 - Least Significant Bit
    full_adder FA0 (
        .a(a[0]),
        .b(b[0]),
        .cin(cin),
        .sum(sum[0]),
        .cout(c1)
    );

    // Full Adder 1
    full_adder FA1 (
        .a(a[1]),
        .b(b[1]),
        .cin(c1),
        .sum(sum[1]),
        .cout(c2)
    );

    // Full Adder 2
    full_adder FA2 (
        .a(a[2]),
        .b(b[2]),
        .cin(c2),
        .sum(sum[2]),
        .cout(c3)
    );

    // Full Adder 3 - Most Significant Bit
    full_adder FA3 (
        .a(a[3]),
        .b(b[3]),
        .cin(c3),
        .sum(sum[3]),
        .cout(cout)
    );

endmodule
