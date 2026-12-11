#pragma once

#include "emulated_pad_config.h"

enum class usio_btn
{
	test,
	coin,
	service,
	enter,
	up,
	down,
	left,
	right,
	taiko_hit_side_left,
	taiko_hit_side_right,
	taiko_hit_center_left,
	taiko_hit_center_right,
	tekken_button1,
	tekken_button2,
	tekken_button3,
	tekken_button4,
	tekken_button5,
	card_tapping,

	gun,

	count
};

struct cfg_usio final : public emulated_pad_config<usio_btn>
{
	cfg_usio(node* owner, const std::string& name) : emulated_pad_config(owner, name) {}

	cfg_pad_btn<usio_btn> test{ this, "Test", usio_btn::test, pad_button::select };
	cfg_pad_btn<usio_btn> coin{ this, "Coin", usio_btn::coin, pad_button::L2 };
	cfg_pad_btn<usio_btn> service{ this, "Service", usio_btn::service, pad_button::R2 };
	cfg_pad_btn<usio_btn> enter{ this, "Enter/Start", usio_btn::enter, pad_button::start };
	cfg_pad_btn<usio_btn> up{ this, "Up", usio_btn::up, pad_button::dpad_up };
	cfg_pad_btn<usio_btn> down{ this, "Down", usio_btn::down, pad_button::dpad_down };
	cfg_pad_btn<usio_btn> left{this, "Left", usio_btn::left, pad_button::dpad_left};
	cfg_pad_btn<usio_btn> right{this, "Right", usio_btn::right, pad_button::dpad_right};
	cfg_pad_btn<usio_btn> taiko_hit_side_left{ this, "Taiko Hit Side Left", usio_btn::taiko_hit_side_left, pad_button::square };
	cfg_pad_btn<usio_btn> taiko_hit_side_right{ this, "Taiko Hit Side Right", usio_btn::taiko_hit_side_right, pad_button::circle };
	cfg_pad_btn<usio_btn> taiko_hit_center_left{ this, "Taiko Hit Center Left", usio_btn::taiko_hit_center_left, pad_button::triangle };
	cfg_pad_btn<usio_btn> taiko_hit_center_right{ this, "Taiko Hit Center Right", usio_btn::taiko_hit_center_right, pad_button::cross };
	cfg_pad_btn<usio_btn> tekken_button1{ this, "Tekken Button 1", usio_btn::tekken_button1, pad_button::square};
	cfg_pad_btn<usio_btn> tekken_button2{ this, "Tekken Button 2", usio_btn::tekken_button2, pad_button::triangle };
	cfg_pad_btn<usio_btn> tekken_button3{ this, "Tekken Button 3", usio_btn::tekken_button3, pad_button::cross };
	cfg_pad_btn<usio_btn> tekken_button4{ this, "Tekken Button 4", usio_btn::tekken_button4, pad_button::circle };
	cfg_pad_btn<usio_btn> tekken_button5{ this, "Tekken Button 5", usio_btn::tekken_button5, pad_button::R1 };
	cfg_pad_btn<usio_btn> card_tapping{ this, "Card Tapping", usio_btn::card_tapping, pad_button::L1 };
	cfg_pad_btn<usio_btn> gun{ this, "Gun", usio_btn::gun, pad_button::mouse };

	// Arcade (from cAmSX3 by Psy3d): two spare bindings per function, so one arcade input can sit on several buttons
	// (Razing Storm's pedal on LT, X and A). Same usio_btn id as the main entry: button_map takes
	// any number of entries per function, so usio.cpp needs no change. "Mouse Button 8" is the
	// unbound placeholder the cAmSX3 usio*.yml files already use; it never fires on Android.
#define CAMS_USIO_ALT(member, label, id) \
	cfg_pad_btn<usio_btn> member##_2{ this, label " 2", usio_btn::id, pad_button::mouse_button_8 }; \
	cfg_pad_btn<usio_btn> member##_3{ this, label " 3", usio_btn::id, pad_button::mouse_button_8 };
	CAMS_USIO_ALT(test, "Test", test)
	CAMS_USIO_ALT(coin, "Coin", coin)
	CAMS_USIO_ALT(service, "Service", service)
	CAMS_USIO_ALT(enter, "Enter/Start", enter)
	CAMS_USIO_ALT(up, "Up", up)
	CAMS_USIO_ALT(down, "Down", down)
	CAMS_USIO_ALT(left, "Left", left)
	CAMS_USIO_ALT(right, "Right", right)
	CAMS_USIO_ALT(taiko_hit_side_left, "Taiko Hit Side Left", taiko_hit_side_left)
	CAMS_USIO_ALT(taiko_hit_side_right, "Taiko Hit Side Right", taiko_hit_side_right)
	CAMS_USIO_ALT(taiko_hit_center_left, "Taiko Hit Center Left", taiko_hit_center_left)
	CAMS_USIO_ALT(taiko_hit_center_right, "Taiko Hit Center Right", taiko_hit_center_right)
	CAMS_USIO_ALT(tekken_button1, "Tekken Button 1", tekken_button1)
	CAMS_USIO_ALT(tekken_button2, "Tekken Button 2", tekken_button2)
	CAMS_USIO_ALT(tekken_button3, "Tekken Button 3", tekken_button3)
	CAMS_USIO_ALT(tekken_button4, "Tekken Button 4", tekken_button4)
	CAMS_USIO_ALT(tekken_button5, "Tekken Button 5", tekken_button5)
	CAMS_USIO_ALT(card_tapping, "Card Tapping", card_tapping)
#undef CAMS_USIO_ALT
};

struct cfg_usios final : public emulated_pads_config<cfg_usio, 4>
{
	cfg_usios() : emulated_pads_config<cfg_usio, 4>("usio") {};
};

extern cfg_usios g_cfg_usio;
