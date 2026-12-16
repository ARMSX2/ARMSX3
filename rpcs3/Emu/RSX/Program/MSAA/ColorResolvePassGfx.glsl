R"(
#version 420
#extension GL_ARB_separate_shader_objects: enable

// The draw-pass twin of ColorResolvePass.glsl, for drivers without multisampled storage images.
// Each sample of the multisampled source becomes one pixel of the larger single-sample target.

#ifdef VULKAN
layout(set=0, binding=0) uniform sampler2DMS fs0;
layout(push_constant) uniform static_data { ivec2 sample_count; };
#else
layout(binding=31) uniform sampler2DMS fs0;
uniform ivec2 sample_count;
#endif

layout(location=0) out vec4 ocol;

void main()
{
	ivec2 out_coord = ivec2(gl_FragCoord.xy);
	ivec2 in_coord = (out_coord / sample_count.xy);
	ivec2 sample_loc = out_coord % sample_count.xy;
	int sample_index = sample_loc.x + (sample_loc.y * sample_count.y);
	ocol = texelFetch(fs0, in_coord, sample_index);
}

)"
