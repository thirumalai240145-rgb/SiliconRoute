module half_adder (
    input wire a,
    input wire b,
    output wire sum,
    output wire carry
);

    // XOR gate for sum
    assign sum = a ^ b;

    // AND gate for carry
    assign carry = a & b;

endmodule
