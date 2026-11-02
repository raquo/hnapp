'use strict';

var input = document.getElementById('header__searchbox__input');

// Show this page's query. When going back or forward, browsers show the page as it was left (bfcache),
// or restore what was typed in the form, so the box could show another query than the URL and results.
function showQuery()
{
	input.value = input.defaultValue;
	// Put the cursor after the query, so that typing refines it
	input.setSelectionRange(input.value.length, input.value.length);
}

showQuery();
addEventListener('pageshow', function (event)
{
	if (event.persisted)
	{
		showQuery();
	}
});

// Focus the search box, except on touch screens, where that would open the keyboard
if (matchMedia('(pointer: fine)').matches)
{
	input.focus();
}
