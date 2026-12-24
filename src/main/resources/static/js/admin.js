// The admin UI's only script besides htmx. The Content-Security-Policy allows scripts from this
// origin and nothing inline, so behaviour is attached here by data- attribute, never in a template.

// Navigation: one dropdown open at a time; any outside click closes it.
document.addEventListener('click', function (e) {
    document.querySelectorAll('details.nav-group[open]').forEach(function (d) {
        if (!d.contains(e.target)) d.removeAttribute('open');
    });
});
document.addEventListener('toggle', function (e) {
    var d = e.target;
    if (!(d instanceof HTMLDetailsElement) || !d.classList.contains('nav-group') || !d.open) return;
    document.querySelectorAll('details.nav-group[open]').forEach(function (o) {
        if (o !== d) o.removeAttribute('open');
    });
}, true);

// data-copy="<text>": copy it to the clipboard.
// data-print: print the page.
document.addEventListener('click', function (e) {
    var copy = e.target.closest('[data-copy]');
    if (copy) {
        if (navigator.clipboard) navigator.clipboard.writeText(copy.dataset.copy);
        return;
    }
    if (e.target.closest('[data-print]')) window.print();
});

// <select data-navigate="/path/">: go to that path plus the chosen value.
document.addEventListener('change', function (e) {
    var select = e.target.closest('select[data-navigate]');
    if (select) location.href = select.dataset.navigate + encodeURIComponent(select.value);
});
