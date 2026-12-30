//
// Created by uab on 5/16/24.
//

#include "options.h"

#include <iostream>
#include <unistd.h>

#include "../util/string_utils.h"

void print_options(const options& opts)
{
    std::cout << "  Inputs:                  " << vec_to_string(opts.inputs) << std::endl;
    std::cout << "  Expected Outputs:        " << vec_to_string(opts.expected_outputs) << std::endl;
    std::cout << "  Waveform Path:           " << opts.waveform_path << std::endl;
    if (opts.seed >= 0) std::cout << "  Traffic seed:            " << opts.seed << std::endl;
    if (opts.whole_frames) std::cout << "  Frames:                  whole, payloads inside their headers, tuser on beat 0" << std::endl;
}

void print_help()
{
    std::cout << "Usage" << std::endl;
    std::cout << "  -i Inputs (specify as hex strings)" << std::endl;
    std::cout << "  -o Expected Outputs (specify as hex strings)" << std::endl;
    std::cout << "  -w Waveform Path" << std::endl;
    std::cout << "  -s Seed for random input gaps and output back-pressure (stream_test only)" << std::endl;
    std::cout << "  -F Whole frames: each -i / -o is a UDP payload, sent inside its headers (stream_test only)" << std::endl;
}

options get_options(int argc, char** argv)
{
    std::vector<std::string> inputs;
    std::vector<std::string> expected_outputs;

    std::string waveform_path;
    int seed = -1;
    bool whole_frames = false;

    int input;
    while ((input = getopt(argc, argv, "i:o:w:s:Fh")) != -1)
    {
        switch (input)
        {
            case 'i':
                inputs.emplace_back(optarg);
                break;
            case 'o':
                expected_outputs.emplace_back(optarg);
                break;
            case 'w':
                waveform_path = std::string(optarg);
                break;
            case 's':
                seed = std::stoi(optarg);
                break;
            case 'F':
                whole_frames = true;
                break;
            case 'h':
            default:
                print_help();
                exit(0);
        }
    }

    return options
    {
        .inputs = std::move(inputs),
        .expected_outputs = std::move(expected_outputs),
        .waveform_path = std::move(waveform_path),
        .seed = seed,
        .whole_frames = whole_frames
    };
}