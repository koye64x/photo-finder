// Shows the face [l, t, r, b] (normalized to the upright photo) of src inside container, with some margin.
// Browsers apply EXIF orientation, so naturalWidth/naturalHeight match the upright image the box refers to.
function cropInto(container, src, box) {
  const img = document.createElement('img');
  img.alt = '';
  img.decoding = 'async';
  img.loading = 'lazy';
  container.appendChild(img);
  if (!box) {
    container.classList.add('whole');
    img.src = src;
    return;
  }
  img.onload = () => {
    const w = img.naturalWidth;
    const h = img.naturalHeight;
    const size = container.clientWidth;
    const side = Math.max((box[2] - box[0]) * w, (box[3] - box[1]) * h) * 1.6;
    const k = size / side;
    img.style.width = w * k + 'px';
    img.style.height = h * k + 'px';
    img.style.left = size / 2 - ((box[0] + box[2]) / 2) * w * k + 'px';
    img.style.top = size / 2 - ((box[1] + box[3]) / 2) * h * k + 'px';
  };
  img.src = src;
}

function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs || {})) {
    if (key === 'class') node.className = value;
    else if (key === 'style') node.style.cssText = value;
    else node.setAttribute(key, value);
  }
  for (const child of children) {
    if (child != null) node.append(child);
  }
  return node;
}

function download(name, text) {
  const url = URL.createObjectURL(new Blob([text], { type: 'text/csv' }));
  const a = el('a', { href: url, download: name });
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}

// Edits survive a reload; storage may be unavailable (private window), the page works without it.
function loadEdits(key) {
  try {
    return JSON.parse(localStorage.getItem(key) || '{}');
  } catch (e) {
    return {};
  }
}

function saveEdits(key, value) {
  try {
    localStorage.setItem(key, JSON.stringify(value));
  } catch (e) {
    // Ignore: edits just will not survive a reload.
  }
}

const CODE_PATTERN = /^[A-Za-z0-9_-]*$/;
