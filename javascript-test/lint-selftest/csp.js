// The CSP rule's self-test (npm run lint:selftest): style writes the policy without
// 'unsafe-inline' blocks, and jQuery's display toggles, which the lint must report; the CSSOM
// writes and classList.toggle at the end it must not. Not served: outside public/.
var p = document.createElement('p');
p.setAttribute('style', 'color: red');
window.$(p).attr('style', 'color: red');
var sheet = document.createElement('style');
window.$(p).toggle(true);
window.$(p).show();
window.$(p).hide();
p.style.color = 'red';
p.style.setProperty('--x', '1');
window.$(p).css('--x', 1);
p.classList.toggle('d-none', true);
window.wlxLintSelftest = [sheet];
