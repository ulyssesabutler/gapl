//
// Created by uab on 5/16/24.
//

#ifndef OPTIONS_H
#define OPTIONS_H

#include <string>
#include <vector>

typedef struct
{
    std::vector<std::string> inputs;
    std::vector<std::string> expected_outputs;
    std::string waveform_path;
    // stream_test.cpp only: random input gaps and output back-pressure from this seed; negative for none.
    int seed;
    // stream_test.cpp only: each -i / -o is a UDP payload, sent as a whole frame with tuser (stream_test.cpp's
    // udp_frame).
    bool whole_frames;
} options;

void print_options(const options& opts);
options get_options(int argc, char** argv);

#endif //OPTIONS_H
