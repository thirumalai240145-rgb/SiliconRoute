module alu_4bit (
    input wire [3:0] a,
    input wire [3:0] b,
    input wire [2:0] opcode,

    output reg [3:0] result,
    output reg carry,
    output wire zero,
    output reg overflow
);

    // Internal arithmetic signal
    reg [4:0] temp;

    // Combinational ALU logic
    always @(*) begin

        // Default assignments
        result = 4'b0000;
        carry = 1'b0;
        overflow = 1'b0;
        temp = 5'b00000;

        case (opcode)

            // 000 - Addition
            3'b000: begin

                temp = {1'b0, a} + {1'b0, b};

                result = temp[3:0];
                carry = temp[4];

                overflow = (~(a[3] ^ b[3])) &
                           (a[3] ^ result[3]);

            end

            // 001 - Subtraction
            3'b001: begin

                temp = {1'b0, a} +
                       {1'b0, ~b} +
                       5'b00001;

                result = temp[3:0];
                carry = temp[4];

                overflow = (a[3] ^ b[3]) &
                           (a[3] ^ result[3]);

            end

            // 010 - Bitwise AND
            3'b010: begin

                result = a & b;

            end

            // 011 - Bitwise OR
            3'b011: begin

                result = a | b;

            end

            // 100 - Bitwise XOR
            3'b100: begin

                result = a ^ b;

            end

            // 101 - Bitwise NOT
            3'b101: begin

                result = ~a;

            end

            // 110 - Logical left shift
            3'b110: begin

                carry = a[3];
                result = a << 1;

            end

            // 111 - Logical right shift
            3'b111: begin

                carry = a[0];
                result = a >> 1;

            end

            // Default operation
            default: begin

                result = 4'b0000;
                carry = 1'b0;
                overflow = 1'b0;

            end

        endcase

    end

    // Zero flag generation
    assign zero = (result == 4'b0000);

endmodule
