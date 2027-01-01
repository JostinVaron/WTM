package app.wtm.ui

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.wtm.R

/** Regla del sistema: lo encendido esta activo. Todo lo demas es vidrio. */
object Ink {
    val ground = Color(0xFF050607); val text = Color(0xFFF3F6F8); val soft = Color(0xA8F3F6F8)
    val lit = Brush.verticalGradient(0f to Color.White, .62f to Color(0xFFEEF5FB), 1f to Color(0xFFFFEEDD))
    val glass = Brush.verticalGradient(listOf(Color(0x21FFFFFF), Color(0x0DFFFFFF)))
    val edge = Brush.verticalGradient(listOf(Color(0x47FFFFFF), Color(0x14FFFFFF)))
}

@OptIn(ExperimentalTextApi::class)
private fun mona(weight: Int, width: Float) = FontFamily(Font(R.font.mona_sans, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight), FontVariation.width(width))))

object Type {
    val title = TextStyle(fontFamily = mona(560, 112f), fontSize = 32.sp, lineHeight = 38.sp, letterSpacing = (-.012).em, color = Ink.text, textAlign = TextAlign.Center)
    val body = TextStyle(fontFamily = mona(440, 100f), fontSize = 16.sp, lineHeight = 23.sp, color = Ink.soft, textAlign = TextAlign.Center)
    val action = TextStyle(fontFamily = mona(600, 106f), fontSize = 17.sp, color = Ink.text)
    val code = TextStyle(fontFamily = mona(520, 118f), fontSize = 68.sp, lineHeight = 74.sp, color = Ink.text, fontFeatureSettings = "tnum", textAlign = TextAlign.Center)
    val small = TextStyle(fontFamily = mona(540, 104f), fontSize = 13.sp, color = Ink.text, fontFeatureSettings = "tnum")
}

@Composable
fun Modifier.press(label: String?, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val down by source.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) .95f else 1f, spring(.55f, 900f), label = "toque")
    return graphicsLayer { scaleX = s; scaleY = s; alpha = if (down) .85f else 1f }
        .clickable(source, null, role = Role.Button, onClick = onClick)
        .semantics { if (label != null) contentDescription = label }
}

@Composable
fun Lit(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.press(null, onClick).defaultMinSize(168.dp, 58.dp).background(Ink.lit, CircleShape).padding(horizontal = 32.dp), Alignment.Center,
) { BasicText(text, style = Type.action.copy(color = Color(0xFF0A0C0E))) }

@Composable
fun Glass(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.press(null, onClick).defaultMinSize(140.dp, 58.dp).background(Ink.glass, CircleShape).border(1.dp, Ink.edge, CircleShape).padding(horizontal = 28.dp), Alignment.Center,
) { BasicText(text, style = Type.action) }

@Composable
fun Quiet(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.press(null, onClick).defaultMinSize(48.dp, 48.dp).padding(horizontal = 16.dp), Alignment.Center,
) { BasicText(text, style = Type.body.copy(fontSize = 14.sp)) }

object Icons {
    const val UNDO = "M8 5L4 9L8 13M4 9H14A5 5 0 0 1 14 19H9"
    const val REDO = "M16 5L20 9L16 13M20 9H10A5 5 0 0 0 10 19H15"
    const val STATS = "M5 19V13M12 19V5M19 19V10"
    const val LEAVE = "M6 6L18 18M18 6L6 18"
    const val BACK = "M14 6L8 12L14 18"
}

/** Boton de la barra: encendido mientras esta activo. */
@Composable
fun Tool(label: String, icon: String? = null, on: Boolean = false, size: Dp = 48.dp, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    val color = if (on) Color(0xFF0A0C0E) else Ink.text
    Box(Modifier.press(label, onClick).size(size).background(if (on) Ink.lit else Brush.verticalGradient(listOf(Color(0x14FFFFFF), Color(0x0AFFFFFF))), shape), Alignment.Center) {
        if (icon == null) BasicText(label, style = Type.small.copy(color = color)) else {
            val p: Path = remember(icon) { PathParser().parsePathString(icon).toPath() }
            Canvas(Modifier.size(22.dp)) { scale(this.size.width / 24f, Offset.Zero) { drawPath(p, color, style = Stroke(1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round)) } }
        }
    }
}

/**
 * Las dos losas de vidrio: la tablet y el telefono. Separadas, no hay conexion; al cruzarse, la
 * interseccion se enciende. Es el logo, la portada y la animacion de conectar.
 */
@Composable
fun Hero(modifier: Modifier, gap: Float, lit: Float, unit: Float, centerY: Float) {
    val g by animateFloatAsState(gap, spring(.72f, 90f), label = "separacion")
    val l by animateFloatAsState(lit, spring(1f, 60f), label = "luz")
    if (Build.VERSION.SDK_INT >= 33) {
        val shader = remember { RuntimeShader(HERO) }
        val brush = remember { ShaderBrush(shader) }
        Canvas(modifier) {
            shader.setFloatUniform("C", size.width / 2, size.height * centerY)
            shader.setFloatUniform("K", size.width / unit)
            shader.setFloatUniform("lit", l); shader.setFloatUniform("gap", g)
            drawRect(brush)
        }
    } else Canvas(modifier) {
        val k = size.width / unit; val c = Offset(size.width / 2, size.height * centerY)
        drawRect(Ink.ground)
        fun slab(x: Float, w: Float, h: Float) {
            val o = Offset(c.x + (x - w) * k, c.y - h * k); val s = Size(w * 2 * k, h * 2 * k); val r = CornerRadius(30 * k)
            drawRoundRect(Ink.glass, o, s, r); drawRoundRect(Ink.edge, o, s, r, style = Stroke(1.5f * k))
        }
        slab(-58 - g * .35f, 196f, 118f); slab(132 + g * .65f, 61f, 132f)
        val x0 = 71 + g * .65f; val x1 = 138 - g * .35f
        if (x1 > x0) drawRect(Ink.lit, Offset(c.x + x0 * k, c.y - 118 * k), Size((x1 - x0) * k, 236 * k), alpha = l)
    }
}

private const val HERO = """
uniform float2 C; uniform float K; uniform float lit; uniform float gap;
float sd(float2 p, float2 b, float r) { float2 q = abs(p) - b + r; return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r; }
float2 gr(float2 p, float2 b, float r) {
  return normalize(float2(sd(p + float2(.5, 0), b, r) - sd(p - float2(.5, 0), b, r), sd(p + float2(0, .5), b, r) - sd(p - float2(0, .5), b, r)) + 1e-5); }
float h(float2 p) { p = fract(p * float2(.1031, .1030)); p += dot(p, p.yx + 33.33); return fract((p.x + p.y) * p.x); }
float3 slab(float3 back, float2 p, float2 b, float r, float dI, float3 Lc) {
  float s = sd(p, b, r); float ins = smoothstep(.6, -.6, s);
  float2 n = gr(p, b, r); float e = clamp(1.0 + s / 15.0, 0.0, 1.0); float bev = e * e;
  float2 L = normalize(float2(-.55, -.83));
  float key = pow(max(dot(n, L), 0.0), 2.2); float fil = pow(max(dot(n, -L), 0.0), 3.0);
  float rim = smoothstep(1.7, .2, abs(s + 1.1)); float near = exp(-max(dI, 0.0) / 70.0) * lit;
  float3 face = back * 1.10 + float3(.030, .034, .038) + float3(.040, .044, .048) * (1.0 - smoothstep(-b.y, b.y * 1.2, p.y + p.x * .25));
  face += bev * (key * float3(.20, .22, .24) + fil * float3(.07, .075, .08));
  face += rim * (key * float3(.78, .82, .86) + fil * float3(.30, .32, .34) + float3(.07) + near * Lc * .95);
  face += bev * near * Lc * .30;
  return mix(back, face, ins); }
half4 main(float2 f) {
  float2 p = (f - C) / K;
  float2 tb = float2(196, 118); float2 pb = float2(61, 132);
  float2 tc = float2(-58.0 - gap * .35, 0); float2 pc = float2(132.0 + gap * .65, 0);
  float dT = sd(p - tc, tb, 30.0); float dP = sd(p - pc, pb, 30.0); float dI = max(dT, dP);
  float y = (p.y + 118.0) / 236.0;
  float3 Lc = mix(float3(.90, .955, 1), float3(1, .905, .80), smoothstep(.35, 1.05, y));
  float2 a = p / float2(900, 420) + float2(0, 1.05);
  float3 col = float3(.018, .021, .025) + float3(.060, .070, .080) * exp(-dot(a, a) * 1.1);
  col += Lc * lit * (.16 * exp(-max(dI, 0.0) / 120.0) + .05 * exp(-max(dI, 0.0) / 320.0));
  col *= 1.0 - .45 * exp(-max(dT, 0.0) / 46.0) * (1.0 - lit * .5) * smoothstep(-200.0, 160.0, p.y);
  float iT = smoothstep(.6, -.6, dT); float iP = smoothstep(.6, -.6, dP);
  col = slab(col, p - tc, tb, 30.0, dI, Lc);
  col *= 1.0 - .38 * iT * exp(-max(dP, 0.0) / 30.0) * (1.0 - lit * .75);
  col += Lc * lit * iT * .22 * exp(-max(dI, 0.0) / 64.0);
  col = slab(col, p - pc, pb, 30.0, dI, Lc);
  col += Lc * lit * iP * .20 * exp(-max(dI, 0.0) / 48.0);
  float3 core = mix(float3(1), Lc, .55) * (1.0 - .10 * smoothstep(0.0, 1.0, y));
  col = mix(col, core, smoothstep(.7, -.7, dI) * lit);
  col += (h(f) - .5) / 255.0 * 2.2;
  return half4(half3(clamp(col, 0.0, 1.0)), 1); }
"""
