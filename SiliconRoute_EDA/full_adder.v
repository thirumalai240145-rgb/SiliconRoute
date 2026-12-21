module full_adder (
    input wire a,
    input wire b,
    input wire cin,
    output wire sum,
    output wire cout
);

    // Internal hardware connections
    wire s1;
    wire c1;
    wire c2;

    // First Half Adder
    assign s1 = a ^ b;
    assign c1 = a & b;

    // Second Half Adder
    assign sum = s1 ^ cin;
    assign c2 = s1 & cin;

    // Final carry generation
    assign cout = c1 | c2;

endmodule
