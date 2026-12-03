#pragma once

// ARMSX3 Vertical Stretch (ARMSX2's setting, EmuCore/GS/StretchY there): the game's picture made
// taller or shorter than fitting it to the window makes it, 10% to 300%. Both presenters draw it
// (VKPresent.cpp, GLPresent.cpp); the app sets it live (android/src/armsx3-core.cpp,
// _armsx3_setVerticalStretch). A display setting of the app's, like Cardboard VR, so it stays out of
// system_config.h.

#include "util/types.hpp"
#include "util/atomic.hpp"
#include "Utilities/geometry.h"

#include <algorithm>

// The picture's height in percent of the fitted picture's; 100 = as fitted.
extern atomic_t<u32> g_vertical_stretch;

namespace rsx
{
	struct vertical_stretch_area
	{
		// Where the stretched picture lands, cut to the window's rows.
		areai visible;
		// How many of the picture's own rows go past the window at visible's y1 and y2 edges.
		u32 cut_y1 = 0;
		u32 cut_y2 = 0;
	};

	// `fit` made `percent` as tall: centred on it, or keeping its y1 edge where it is when the portrait
	// render position (apply_render_position) moved the picture there. Whatever lands outside the
	// window's rows 0 to window_h is cut off; `rows` is the picture's height in its own pixels, for the
	// cut counts.
	inline vertical_stretch_area stretch_vertically(const areai& fit, u32 percent, bool keep_y1, s32 window_h, u32 rows)
	{
		const s32 fit_h = fit.height();

		if (fit_h <= 0 || fit.width() <= 0 || window_h <= 0)
		{
			return { fit };
		}

		const s32 h = std::max<s32>(1, static_cast<s32>((s64{ fit_h } * percent + 50) / 100));
		const s32 y1 = keep_y1 ? fit.y1 : fit.y1 + (fit_h - h) / 2;
		const s32 y2 = y1 + h;

		vertical_stretch_area result;
		result.visible = { fit.x1, std::max(y1, 0), fit.x2, std::min(y2, window_h) };

		// The picture's rows behind that many of the window's, rounded.
		const auto rows_behind = [&](s32 window_rows)
		{
			return static_cast<u32>((s64{ window_rows } * rows + h / 2) / h);
		};

		result.cut_y1 = rows_behind(result.visible.y1 - y1);
		result.cut_y2 = rows_behind(y2 - result.visible.y2);

		// The fitted rect lies inside the window, so at least a third of the picture always shows. Never
		// cut all of it regardless.
		if (rows && result.cut_y1 + result.cut_y2 >= rows)
		{
			result.cut_y1 = std::min(result.cut_y1, rows - 1);
			result.cut_y2 = rows - 1 - result.cut_y1;
		}

		return result;
	}
}
