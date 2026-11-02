// Focus the search box, except on touch screens, where that would open the keyboard
'use strict';

if (matchMedia('(pointer: fine)').matches)
{
	var input = document.getElementById('header__searchbox__input');
	input.focus();
	// Put the cursor after the current query, so that typing refines it
	input.setSelectionRange(input.value.length, input.value.length);
}
